package com.example.data.remote.adult

import com.example.data.remote.anilist.CoilImageConfig
import com.example.data.remote.common.AdultContentBlacklist
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleNormalizer
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import java.io.File
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject


/**
 * Title strength for adult cards (sex-video + animation share
 * this). A card title is WEAK when it is blank, generic
 * ("video", "untitled", the Persian no-title label), truncated
 * with an ellipsis, slug-like, or too short to mean anything.
 * Weak titles are strengthened, in order, from a fuller
 * duplicate on the same page, from the page URL slug, and
 * finally from the item's own details page (bounded + cached
 * in the clients) — so a card almost never shows no title.
 * Candidates still pass the shared blacklist before use.
 */
object AdultTitles {
  private val genericTitles =
    setOf(
      "video", "videos", "untitled", "no title", "بدون عنوان",
      "unknown", "hd video", "full video", "watch online",
      "online", "movie", "clip", "animation", "animated",
    )
  private val slugStopTokens =
    setOf(
      "video", "videos", "watch", "online", "hd", "full",
      "1080p", "720p", "480p", "360p", "4k", "html", "php",
    )
  private val siteSuffixes =
    setOf(
      "pornhub", "pornhub.com", "redtube", "redtube.com",
      "eporner", "eporner.com", "hqporner", "hqporner.com",
      "freepornvideos", "xvideos", "xvideos.com", "xnxx",
      "xnxx.com", "xhamster", "xhamster.com", "porntrex",
      "youjizz", "tube8", "thumbzilla", "tnaflix",
      "rule34video", "porn3dx", "rule34 tube", "hentaigasm",
      "watchhentai", "hentaimama",
    )

  fun isTruncated(title: String): Boolean {
    val t = title.trim()
    return t.endsWith("...") || t.endsWith("…")
  }

  fun isWeak(title: String): Boolean {
    val t = title.trim()
    if (t.length < 3) return true
    if (t.none { it.isLetterOrDigit() }) return true
    if (t.count { it.isLetter() } < 2) return true
    if (t.lowercase() in genericTitles) return true
    // fix208: a bare site name ("Pornhub" — the lite/gate
    // page title) is not a video title.
    if (t.lowercase() in siteSuffixes) return true
    if (isTruncated(t)) return true
    if (' ' !in t && t.count { it == '-' } >= 2) return true
    if (' ' !in t && t.count { it == '_' } >= 2) return true
    return false
  }

  /** The stronger of [current] and [candidate]; never downgrades. */
  fun better(current: String, candidate: String?): String {
    val c = candidate?.trim().orEmpty()
    if (c.isBlank() || isWeak(c)) return current
    if (isWeak(current)) return c
    if (isTruncated(current) && c.length > current.trim().length) {
      return c
    }
    return current
  }

  /**
   * A fuller same-page duplicate of a truncated title: the
   * candidate must literally continue the visible prefix, so a
   * different video's title is never borrowed.
   */
  fun prefixBorrow(
    current: String,
    candidates: List<String>,
  ): String? {
    val base =
      current.trim().removeSuffix("...").removeSuffix("…")
        .trim().lowercase()
    if (base.length < 8) return null
    return candidates.firstOrNull { candidate ->
      val c = candidate.trim()
      !isWeak(c) &&
        c.length > current.trim().length &&
        c.lowercase().startsWith(base)
    }
  }

  /**
   * Human title from the page URL slug — most tubes put the
   * real title in the path (".../some-real-title-12345").
   * Id-like and stop tokens are dropped; at least two real
   * words must remain.
   */
  fun slugTitle(pageUrl: String): String? {
    val path =
      pageUrl.substringBefore('?').substringBefore('#')
    val segments = path.split('/').filter { it.isNotBlank() }
    val parts =
      if (segments.firstOrNull()?.contains('.') == true) {
        segments.drop(1)
      } else {
        segments
      }
    val slug =
      parts.maxByOrNull { segment ->
        segment.count { it == '-' || it == '_' }
      } ?: return null
    if (slug.count { it == '-' || it == '_' } < 1) return null
    val noExtension =
      if ('.' in slug) slug.substringBeforeLast('.') else slug
    val tokens =
      noExtension.split('-', '_')
        .map { decodeToken(it) }
        .filter { it.isNotBlank() }
        .dropWhile { isIdToken(it) }
        .dropLastWhile { isIdToken(it) }
        .filter { it.lowercase() !in slugStopTokens }
    if (tokens.size < 2) return null
    val title =
      tokens.joinToString(" ")
        .replaceFirstChar { it.uppercaseChar() }
    return title.takeIf { !isWeak(it) }
  }

  private fun isIdToken(token: String): Boolean {
    if (token.all { it.isDigit() }) return token.length >= 3
    // Hex/hash-like id token: long, mixed letters + digits.
    return token.length >= 8 &&
      token.any { it.isDigit() } &&
      token.all { it.isLetterOrDigit() } &&
      token.count { it.isDigit() } >= 2
  }

  private fun decodeToken(token: String): String =
    try {
      URLDecoder.decode(token.replace("+", "%2B"), "UTF-8").trim()
    } catch (_: Exception) {
      token.trim()
    }

  /**
   * Clean a details-page title (og:title / h1 / title tag):
   * drop a trailing site suffix after "|" always, and after
   * " - " only when the suffix is a known site name or a
   * domain — a real " - Part 2" ending survives.
   */
  fun cleanPageTitle(raw: String?): String? {
    var t = raw?.trim().orEmpty()
    if (t.isBlank()) return null
    val pipeIndex = t.lastIndexOf(" | ")
    if (pipeIndex > 0 && t.length - pipeIndex <= 44) {
      t = t.substring(0, pipeIndex).trim()
    } else {
      val dashIndex = t.lastIndexOf(" - ")
      if (dashIndex > 0) {
        val suffix = t.substring(dashIndex + 3).trim()
        if (
          suffix.lowercase() in siteSuffixes ||
            ('.' in suffix && ' ' !in suffix && suffix.length <= 30)
        ) {
          t = t.substring(0, dashIndex).trim()
        }
      }
    }
    return t.takeIf { !isWeak(it) }
  }

  /** True when a derived candidate must not be shown. */
  fun isBlockedCandidate(candidate: String?): Boolean =
    !candidate.isNullOrBlank() &&
      AdultContentBlacklist.isBlockedText(candidate)
}

/**
 * Sex-video search outcome. [results] are real videos from the eight
 * sources only. There are no genre counts here: the sex-video genre
 * list is the fixed proven vocabulary ([SexVideoGenres.GENRES]),
 * not a live catalog aggregation like the Hanime genres.
 *
 * 1.0.36: [hasMore] is true while at least one source's raw page
 * was non-empty — another page may exist. The caller pages on
 * while it is true; a page where every source comes back empty
 * ends the paging.
 */
data class SexVideoSearchOutcome(
  val results: List<Anime>,
  val hasMore: Boolean,
)

/**
 * One sex-video feed page for a «مشاهده همه» section page
 * (1.0.36). Same [hasMore] rule as [SexVideoSearchOutcome].
 */
data class SexVideoFeedPage(
  val items: List<Anime>,
  val hasMore: Boolean,
  // fix234: animation only — the separate newest row (dated
  // proven-fresh sources, globally date-sorted). Default
  // empty keeps every sex-video constructor unchanged.
  val newest: List<Anime> = emptyList(),
)

/**
 * Sex-video home feeds (Anime lists, like [AdultFeeds] for hentai).
 *
 * 1.0.40: [fullVideo] is the "full video 18+" row — FreePornVideos
 * ONLY, its latest feed filtered to the site's own "Full Video"
 * cards (see [SexVideoApiClient.fetchFullVideoFeedPage]). No other
 * source ever feeds this list.
 *
 * 1.0.42: [brazzers] is the "Brazzers" studio row — FreePornVideos
 * ONLY, its /networks/brazzers-com/ feed (see
 * [SexVideoApiClient.fetchBrazzersFeedPage]).
 *
 * fix235: [topRated] is the top-rated row — the same sources
 * merged by rating (see [SexVideoApiClient.fetchFeedPage]).
 */
data class SexVideoHomeFeeds(
  val trending: List<Anime>,
  val newest: List<Anime>,
  val topRated: List<Anime> = emptyList(),
  val fullVideo: List<Anime> = emptyList(),
  val brazzers: List<Anime> = emptyList(),
)

/**
 * Sex-video (18+ real movies, NOT hentai) resolver (1.0.35).
 *
 * Feeds + search come from [SexVideoApiClient] (Pornhub -> RedTube ->
 * Eporner -> HQPorner -> FreePornVideos (1.0.40) -> XVideos -> XNXX -> xHamster, best first). Playback
 * resolves a video's own page to direct MP4s (HLS fallback where a
 * source only offers a manifest); when the own source fails, the
 * same title is tried on the next sources, with the 1.0.24 identity
 * proof ([TitleNormalizer.isDuplicate] >= 0.80) — a different title
 * is never silently substituted, and a title that exhausts all
 * sources reports [NetworkFailure.NotAvailableInAnySource].
 *
 * Identity: source ids are strings (Pornhub viewkeys, Eporner ids,
 * XVideos slugs), so domain ids are a stable hash of
 * `source|rawId` inside the sex-video range ([SourceIds] 4M-10M).
 * The id alone cannot be inverted back to the video, so every
 * fetched video is registered in an in-memory registry AND a small
 * disk JSON cache ([REGISTRY_CACHE_FILE], cap 500) — details and
 * resolve look the video up there. When the registry misses
 * (cache wiped), the episode's stored page URL rebuilds the item:
 * the source comes from the URL host and the raw id from the URL
 * itself, so playback still works. No fake entries are ever made.
 *
 * Every suspend function returns a [NetworkResult] (or a boolean)
 * and never throws, except for coroutine cancellation, which is
 * rethrown.
 */
class SexVideoResolver(
  private val apiClient: SexVideoApiClient,
  private val cacheDir: File?,
) {
  private val registry = LinkedHashMap<Int, SexVideoItem>()
  private var registryLoadedFromDisk = false

  // 1.0.49: last-seen Anime cache — the fallback for fetchDetails
  // when the registry evicted the video (Fix 2a). The
  // repository cannot pass the tapped Anime (navigation carries only
  // the id), so the resolver remembers every Anime it hands out —
  // feeds, feed pages, search pages — keyed by domain id, eldest
  // evicted. Each entry holds a title + urls + one episode, roughly
  // 1 KB, so 2,000 entries is ~2 MB at most.
  private val lastSeenAnime = LinkedHashMap<Int, Anime>()
  private val lastSeenLock = Any()

  // 1.0.51: proven-dead ids — sex videos a full resolve proved gone
  // (see [markDead]). Text ids only, in private app storage
  // ([DEAD_CACHE_FILE]) — the same pattern as the registry file.
  // No posters, no public storage, ever.
  private val deadIds = LinkedHashSet<Int>()
  private var deadLoadedFromDisk = false

  // 1.0.88: speed. Every home unlock / section page / search
  // page used to re-run the full multi-source fan-out (16 feed
  // requests, 11-13 per page) with no cache at all. Merged
  // pages are now cached briefly in memory and the next page
  // prefetches in the background, so see-all and load-more
  // answer instantly. A manual home refresh bypasses the
  // feeds cache (forceRefresh).
  private val pageCacheLock = Any()
  private val pageCache = LinkedHashMap<String, Pair<Long, Any>>()
  // Title patches register from the client's background
  // scope while pages register from caller scopes; the
  // registry map itself is not thread-safe.
  private val registryLock = Any()
  private val prefetchScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val prefetching = HashSet<String>()

  // fix212: Pair.first is the entry's EXPIRY. A complete page
  // keeps the 5-min TTL; an incomplete one (a source cut at
  // the soft deadline) only 60 s, so the cut source's newest
  // items surface on the next load instead of after 5 minutes.
  @Suppress("UNCHECKED_CAST")
  private fun <T> cachedPage(key: String): T? =
    synchronized(pageCacheLock) {
      val entry = pageCache[key] ?: return@synchronized null
      if (System.currentTimeMillis() >= entry.first) {
        pageCache.remove(key)
        null
      } else {
        entry.second as T
      }
    }

  private fun storePage(key: String, value: Any, complete: Boolean = true) {
    synchronized(pageCacheLock) {
      pageCache[key] =
        System.currentTimeMillis() +
          (if (complete) PAGE_CACHE_TTL_MS else INCOMPLETE_PAGE_TTL_MS) to
          value
      while (pageCache.size > MAX_CACHED_PAGES) {
        pageCache.remove(pageCache.keys.first())
      }
    }
  }

  private fun prefetch(key: String, block: suspend () -> Unit) {
    // fix258: Data Saver means no speculative downloads — the
    // next page loads when the user actually scrolls to it.
    if (CoilImageConfig.isDataSaverEnabled) return
    if (cachedPage<Any>(key) != null) return
    val started = synchronized(pageCacheLock) { prefetching.add(key) }
    if (!started) return
    prefetchScope.launch {
      try {
        delay(PREFETCH_DELAY_MS)
        block()
      } catch (_: Exception) {
        // Best effort only; the real load refetches.
      } finally {
        synchronized(pageCacheLock) { prefetching.remove(key) }
      }
    }
  }

  private fun rememberAnime(animes: List<Anime>) {
    if (animes.isEmpty()) return
    synchronized(lastSeenLock) {
      for (anime in animes) {
        lastSeenAnime.remove(anime.id)
        lastSeenAnime[anime.id] = anime
        while (lastSeenAnime.size > LAST_SEEN_MAX_ITEMS) {
          lastSeenAnime.remove(lastSeenAnime.keys.first())
        }
      }
    }
  }

  /** True when at least one sex-video source answers. */
  suspend fun probeReachability(): Boolean {
    return try {
      when (
        val result =
          apiClient.fetchFeeds(
            onTitlesUpdated = titleUpdateSink(null),
          )
      ) {
        is NetworkResult.Success -> true
        is NetworkResult.Error -> false
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  /** fix199 work8: sex-video channel vocabulary. */
  suspend fun channelVocabulary(): List<AdultChannelOption> =
    apiClient.fetchChannelVocabulary()

  /** fix203: live channel/model suggestions by typed name. */
  suspend fun channelSuggestions(
    query: String,
    onPart: ((List<AdultChannelOption>) -> Unit)? = null,
  ): List<AdultChannelOption> =
    apiClient.suggestChannels(query, onPart)

  suspend fun fetchFeeds(
    forceRefresh: Boolean = false,
    // Staged loading: home rows as each source lands.
    onPartial: ((SexVideoHomeFeeds) -> Unit)? = null,
    // Background title strengthening: batches of cards
    // whose weak title improved after the page returned.
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
  ): NetworkResult<SexVideoHomeFeeds> {
    if (!forceRefresh) {
      cachedPage<SexVideoHomeFeeds>(FEEDS_CACHE_KEY)?.let { cached ->
        return NetworkResult.Success(
          refreshCachedFeeds(cached, onTitlesUpdated),
          fromCache = true,
        )
      }
    }
    return try {
      when (
        val result =
          apiClient.fetchFeeds(
            onPartial =
              if (onPartial == null) {
                null
              } else {
                { partial ->
                  onPartial(registerFeeds(partial, saveDisk = false))
                }
              },
            onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
          )
      ) {
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          var homeFeeds = registerFeeds(result.data, saveDisk = true)
          // fix228: the two single-source rows fill from
          // the other sources when their source slept.
          if (homeFeeds.fullVideo.isEmpty()) {
            studioFallbackPage(
              "full video", 1, brazzers = false, onTitlesUpdated,
            )?.let {
              homeFeeds = homeFeeds.copy(fullVideo = it.items)
            }
          }
          if (homeFeeds.brazzers.isEmpty()) {
            studioFallbackPage(
              "brazzers", 1, brazzers = true, onTitlesUpdated,
            )?.let {
              homeFeeds = homeFeeds.copy(brazzers = it.items)
            }
          }
          if (homeFeeds.trending.isNotEmpty() ||
            homeFeeds.newest.isNotEmpty() ||
            homeFeeds.topRated.isNotEmpty()
          ) {
            storePage(FEEDS_CACHE_KEY, homeFeeds, result.data.complete)
          }
          NetworkResult.Success(homeFeeds, result.fromCache)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.40: [sources] restricts the search to the picked sources
   * (empty = all eight — the filter default). The restriction is
   * applied by the client before merging, so an unpicked source
   * contributes nothing, not even to [SexVideoSearchOutcome.hasMore].
   */
  suspend fun search(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    sources: Set<SexVideoSource> = emptySet(),
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((SexVideoSearchOutcome) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> =
    searchPage(
      query,
      genres,
      countries,
      page = 1,
      sources = sources,
      channels = channels,
      onPartial = onPartial,
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )

  /**
   * 1.0.36: one further search page (page 2+). Same query + genres +
   * countries as [search] — the caller pages on while
   * [SexVideoSearchOutcome.hasMore] is true.
   */
  suspend fun searchPage(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int,
    sources: Set<SexVideoSource> = emptySet(),
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((SexVideoSearchOutcome) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> =
    searchPageInternal(
      query,
      genres,
      countries,
      page,
      sources,
      channels,
      true,
      onPartial,
      onTitlesUpdated,
      forceRefresh,
    )

  private suspend fun searchPageInternal(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int,
    sources: Set<SexVideoSource>,
    channels: Set<AdultChannelOption>,
    prefetchNext: Boolean,
    onPartial: ((SexVideoSearchOutcome) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> {
    val cacheKey =
      "search|" + query.trim().lowercase() + "|" +
        genres.sorted().joinToString(",") + "|" +
        countries.sorted().joinToString(",") + "|" +
        sources.map { it.name }.sorted().joinToString(",") + "|" +
        channels.map { it.key }.sorted().joinToString(",") +
        "|" + page
    if (!forceRefresh) cachedPage<SexVideoSearchOutcome>(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetch(cacheKey + "|next") {
          searchPageInternal(
            query, genres, countries, page + 1, sources,
            channels, false,
          )
        }
      }
      return NetworkResult.Success(
        cached.copy(
          results = refreshCachedTitles(cached.results, onTitlesUpdated),
        ),
        fromCache = true,
      )
    }
    return try {
      when (
        val result =
          apiClient.searchSexVideos(
            query = query,
            genres = genres,
            countries = countries,
            page = page,
            sources = sources,
            channels = channels,
            onPartial =
              if (onPartial == null) {
                null
              } else {
                { partial ->
                  onPartial(
                    SexVideoSearchOutcome(
                      results =
                        registerAll(partial.items, saveDisk = false)
                          .map { it.toAnime() }
                          .also { rememberAnime(it) },
                      hasMore = partial.hasMore,
                    ),
                  )
                }
              },
            onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
          )
      ) {
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = registerAll(result.data.items)
          val results = items.map { it.toAnime() }
          // 1.0.49: remember for the fetchDetails fallback (Fix 2a).
          rememberAnime(results)
          val outcome =
            SexVideoSearchOutcome(
              results = results,
              hasMore = result.data.hasMore,
            )
          if (results.isNotEmpty()) {
            storePage(cacheKey, outcome, result.data.complete)
          }
          if (prefetchNext && outcome.hasMore) {
            prefetch(cacheKey + "|next") {
              searchPageInternal(
                query, genres, countries, page + 1, sources,
                channels, false,
              )
            }
          }
          NetworkResult.Success(outcome)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.36: one feed page for a «مشاهده همه» section page —
   * [kind] picks most-viewed, newest-first or (fix235) top-rated.
   * Page 1 is what the home rows show; later pages keep coming
   * while [SexVideoFeedPage.hasMore] is true.
   */
  suspend fun fetchFeedPage(
    kind: SexVideoFeedKind,
    page: Int,
    onPartial: ((SexVideoFeedPage) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> =
    fetchFeedPageInternal(
      kind, page, true, onPartial, onTitlesUpdated, forceRefresh,
    )

  private suspend fun fetchFeedPageInternal(
    kind: SexVideoFeedKind,
    page: Int,
    prefetchNext: Boolean,
    onPartial: ((SexVideoFeedPage) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    val cacheKey = "feed|" + kind.name + "|" + page
    if (!forceRefresh) cachedPage<SexVideoFeedPage>(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetch(cacheKey + "|next") {
          fetchFeedPageInternal(kind, page + 1, false)
        }
      }
      return NetworkResult.Success(
        cached.copy(
          items = refreshCachedTitles(cached.items, onTitlesUpdated),
        ),
        fromCache = true,
      )
    }
    return try {
      when (
        val result =
          apiClient.fetchFeedPage(
            kind = kind,
            page = page,
            onPartial =
              if (onPartial == null) {
                null
              } else {
                { partial ->
                  onPartial(
                    SexVideoFeedPage(
                      items =
                        registerAll(partial.items, saveDisk = false)
                          .map { it.toAnime() }
                          .also { rememberAnime(it) },
                      hasMore = partial.hasMore,
                    ),
                  )
                }
              },
            onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
          )
      ) {
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = registerAll(result.data.items)
          val animes = items.map { it.toAnime() }
          // 1.0.49: remember for the fetchDetails fallback (Fix 2a).
          rememberAnime(animes)
          val feedPage =
            SexVideoFeedPage(items = animes, hasMore = result.data.hasMore)
          if (animes.isNotEmpty()) {
            storePage(cacheKey, feedPage, result.data.complete)
          }
          if (prefetchNext && feedPage.hasMore) {
            prefetch(cacheKey + "|next") {
              fetchFeedPageInternal(kind, page + 1, false)
            }
          }
          NetworkResult.Success(feedPage)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * fix228: fill a single-source studio row from the
   * other sources when its own source is down/empty.
   * Same parallel search as the search tab, own source
   * excluded; a row only keeps videos that prove they
   * belong (studio name in title/tags/uploader, or a
   * real full-length duration / full-video marker).
   * Null when nothing proven answered.
   */
  private suspend fun studioFallbackPage(
    query: String,
    page: Int,
    brazzers: Boolean,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): SexVideoFeedPage? {
    val result =
      try {
        apiClient.searchSexVideos(
          query = query,
          genres = emptySet(),
          countries = emptySet(),
          page = page,
          sources =
            SexVideoSource.entries
              .filter { it != SexVideoSource.FREEPORNVIDEOS }
              .toSet(),
          onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        return null
      }
    val items =
      when (result) {
        is NetworkResult.Success -> result.data.items
        is NetworkResult.Error -> return null
      }.filter { item ->
        if (brazzers) {
          val haystack =
            (listOf(item.title, item.uploader.orEmpty()) + item.tags)
              .joinToString(" ")
              .lowercase()
          "brazzers" in haystack
        } else {
          item.isFullVideo ||
            (item.durationSeconds ?: 0) >= 20 * 60 ||
            "full video" in item.title.lowercase() ||
            item.tags.any { "full video" in it.lowercase() }
        }
      }
    if (items.isEmpty()) return null
    val animes =
      registerAll(items).map { it.toAnime() }
        .also { rememberAnime(it) }
    if (animes.isEmpty()) return null
    return SexVideoFeedPage(
      items = animes,
      hasMore =
        (result as NetworkResult.Success).data.hasMore,
    )
  }

  /**
   * 1.0.40: one "full video 18+" page for its «مشاهده همه» section
   * page — FreePornVideos ONLY, latest feed filtered to the site's
   * own "Full Video" cards. Pages endlessly like the other
   * sex-video sections ([SexVideoFeedPage.hasMore] is judged on the
   * raw latest page, so a filtered-empty page never ends the paging
   * early).
   */
  suspend fun fetchFullVideoFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> =
    fetchFullVideoFeedPageInternal(page, true, onTitlesUpdated, forceRefresh)

  private suspend fun fetchFullVideoFeedPageInternal(
    page: Int,
    prefetchNext: Boolean,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    val cacheKey = "full|" + page
    if (!forceRefresh) cachedPage<SexVideoFeedPage>(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetch(cacheKey + "|next") {
          fetchFullVideoFeedPageInternal(page + 1, false)
        }
      }
      return NetworkResult.Success(
        cached.copy(
          items = refreshCachedTitles(cached.items, onTitlesUpdated),
        ),
        fromCache = true,
      )
    }
    return try {
      // fix228: own source capped at 20 s; on error/empty
      // the other sources fill the row (short cache, so
      // the own source returns as soon as it recovers).
      val capped =
        withTimeoutOrNull(20_000L) {
          apiClient.fetchFullVideoFeedPage(
            page = page,
            onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
          )
        }
      when (
        val result = capped
          ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
      ) {
        is NetworkResult.Error ->
          studioFallbackPage(
            "full video", page, brazzers = false, onTitlesUpdated,
          )?.also { storePage(cacheKey, it, complete = false) }
            ?.let { NetworkResult.Success(it) }
            ?: NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = registerAll(result.data.items)
          val animes = items.map { it.toAnime() }
          // 1.0.49: remember for the fetchDetails fallback (Fix 2a).
          rememberAnime(animes)
          val feedPage =
            if (animes.isEmpty()) {
              studioFallbackPage(
                "full video", page, brazzers = false, onTitlesUpdated,
              ) ?: SexVideoFeedPage(
                items = animes, hasMore = result.data.hasMore,
              )
            } else {
              SexVideoFeedPage(
                items = animes, hasMore = result.data.hasMore,
              )
            }
          if (feedPage.items.isNotEmpty()) {
            storePage(
              cacheKey,
              feedPage,
              result.data.complete && animes.isNotEmpty(),
            )
          }
          if (prefetchNext && feedPage.hasMore) {
            prefetch(cacheKey + "|next") {
              fetchFullVideoFeedPageInternal(page + 1, false)
            }
          }
          NetworkResult.Success(feedPage)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.42: one "Brazzers" studio page for its «مشاهده همه»
   * section page — FreePornVideos ONLY, its /networks/brazzers-com/
   * feed. Pages endlessly like the other sex-video sections.
   */
  suspend fun fetchBrazzersFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> =
    fetchBrazzersFeedPageInternal(page, true, onTitlesUpdated, forceRefresh)

  private suspend fun fetchBrazzersFeedPageInternal(
    page: Int,
    prefetchNext: Boolean,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    val cacheKey = "brazzers|" + page
    if (!forceRefresh) cachedPage<SexVideoFeedPage>(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetch(cacheKey + "|next") {
          fetchBrazzersFeedPageInternal(page + 1, false)
        }
      }
      return NetworkResult.Success(
        cached.copy(
          items = refreshCachedTitles(cached.items, onTitlesUpdated),
        ),
        fromCache = true,
      )
    }
    return try {
      val capped =
        withTimeoutOrNull(20_000L) {
          apiClient.fetchBrazzersFeedPage(
            page = page,
            onTitlesUpdated = titleUpdateSink(onTitlesUpdated),
          )
        }
      when (
        val result = capped
          ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
      ) {
        is NetworkResult.Error ->
          studioFallbackPage(
            "brazzers", page, brazzers = true, onTitlesUpdated,
          )?.also { storePage(cacheKey, it, complete = false) }
            ?.let { NetworkResult.Success(it) }
            ?: NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = registerAll(result.data.items)
          val animes = items.map { it.toAnime() }
          // 1.0.49: remember for the fetchDetails fallback (Fix 2a).
          rememberAnime(animes)
          val feedPage =
            if (animes.isEmpty()) {
              studioFallbackPage(
                "brazzers", page, brazzers = true, onTitlesUpdated,
              ) ?: SexVideoFeedPage(
                items = animes, hasMore = result.data.hasMore,
              )
            } else {
              SexVideoFeedPage(
                items = animes, hasMore = result.data.hasMore,
              )
            }
          if (feedPage.items.isNotEmpty()) {
            storePage(
              cacheKey,
              feedPage,
              result.data.complete && animes.isNotEmpty(),
            )
          }
          if (prefetchNext && feedPage.hasMore) {
            prefetch(cacheKey + "|next") {
              fetchBrazzersFeedPageInternal(page + 1, false)
            }
          }
          NetworkResult.Success(feedPage)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  suspend fun fetchDetails(domainId: Int): NetworkResult<Anime> {
    return try {
      // 1.0.49 (Fix 2a): the registry caps at REGISTRY_MAX_ITEMS and
      // evicts eldest — in a long endless-scroll session the video
      // was often gone by tap time, and fetchDetails had no fallback
      // (unlike resolveStreams), so details failed with NotFound.
      // Rebuild from the last-seen Anime instead: it carries the
      // page URL, and rebuildFromAnime re-registers the video.
      val item = lookup(domainId) ?: run {
        val seen = synchronized(lastSeenLock) { lastSeenAnime[domainId] }
        seen?.let { rebuildFromAnime(it) }
      } ?: return NetworkResult.Error(NetworkFailure.NotFound())
      // Keep the REQUESTED id: item.toAnime() alone re-mints the
      // base hash id, which differs after a collision nudge and
      // would key history/progress to another video's id.
      NetworkResult.Success(item.toAnime(domainId))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.49 (Fix 1): current thumbs for the given domain ids — the
   * registry holds borrowed thumbs too (see [register]), so the
   * home/section re-map on return reads them here, no network.
   */
  fun thumbsFor(domainIds: Collection<Int>): Map<Int, String> {
    val out = LinkedHashMap<Int, String>()
    for (domainId in domainIds) {
      lookup(domainId)?.thumbUrl?.takeIf { it.isNotBlank() }?.let { out[domainId] = it }
    }
    return out
  }

  /**
   * Current registry cards for the given domain ids (borrowed
   * thumbs included) — the title/poster re-map seam for
   * already-loaded lists on return from details. No network.
   */
  fun registryCardsFor(domainIds: Collection<Int>): Map<Int, Anime> {
    val out = LinkedHashMap<Int, Anime>()
    for (domainId in domainIds) {
      if (!SourceIds.isSexVideoId(domainId)) continue
      lookup(domainId)?.let { out[domainId] = it.toAnime(domainId) }
    }
    return out
  }

  /**
   * 1.0.52: the dead ids among [domainIds] — the re-filter seam for
   * already-loaded lists (HomeViewModel/SectionViewModel refresh on
   * return). Reuses the 1.0.51 dead set ([isDead]); no network, no
   * refetch — a plain in-memory lookup (the disk file is read once,
   * on first use, like the registry). The dead rule itself is
   * untouched: only a full resolve that proved the video gone
   * (1.0.51) ever puts an id in the set.
   */
  fun deadIdsFor(domainIds: Collection<Int>): Set<Int> {
    val out = LinkedHashSet<Int>()
    for (domainId in domainIds) {
      if (isDead(domainId)) out.add(domainId)
    }
    return out
  }

  /**
   * 1.0.48: details-page-only poster borrow. When a sex video's own
   * source shipped no usable thumb (coverImageUrl null — 1.0.47's
   * [SexVideoApiClient.validThumbUrl] already nulls broken thumbs at
   * parse), look for the same video on the OTHER sources and borrow
   * the first VALID thumb found. Identity proof is mandatory — the
   * same rule as the playback fallback below
   * ([TitleNormalizer.isDuplicate] >= 0.80, best score per source)
   * — a different title's poster is never substituted. Bounded:
   * one lookup, first page only, the other sources in parallel
   * under their existing per-source timeouts
   * ([SexVideoApiClient.searchSource] never throws); a borrowed
   * thumb is validated with [SexVideoApiClient.validThumbUrl] and
   * persisted in the registry (+ disk cache) so the next open shows
   * it even if this screen is already gone. Returns the borrowed
   * thumb URL, or null when nothing usable was found. Never throws
   * except for coroutine cancellation. The details screen never
   * waits on this — the ViewModel calls it after emitting details.
   */
  suspend fun borrowPoster(
    domainId: Int,
    // fix230: the poster-heal path forces a borrow even
    // when a thumb URL exists — it is the one that just
    // failed to load. The details-page borrow keeps the
    // old null-only behaviour.
    force: Boolean = false,
  ): String? {
    return try {
      val item = lookup(domainId) ?: return null
      if (!force && !item.thumbUrl.isNullOrBlank()) return null
      val title = item.title.trim()
      if (title.isBlank()) return null
      if (AnimationBlacklist.isBlockedText(title) ||
        AnimationBlacklist.isBlockedTags(item.tags)
      ) {
        return null
      }
      // 1.0.49 (Fix 0): the borrow logged nothing, so the next phone
      // test was blind about whether it ran. Log start / ok / miss /
      // fail — domain ids and sources only, never titles or URLs.
      val startMs = System.currentTimeMillis()
      DiagLogger.log("BORROW", "start domainId=$domainId source=${item.source}")
      // fix230: sequential, source order, first proven
      // valid thumb stops the walk — no parallel fan-out.
      // Per-source 20 s cap inside a 60 s total budget.
      val deadlineMs = startMs + 60_000L
      for (source in SexVideoSource.entries) {
        if (source == item.source) continue
        val budget =
          minOf(20_000L, deadlineMs - System.currentTimeMillis())
        if (budget <= 0L) break
        val candidates =
          withTimeoutOrNull(budget) {
            apiClient.searchSource(source, title)
          } ?: continue
        val best =
          candidates
            .filter { candidate ->
              !AnimationBlacklist.isBlockedText(candidate.title) &&
                !AnimationBlacklist.isBlockedTags(candidate.tags) &&
                TitleNormalizer.isDuplicate(title, candidate.title)
            }
            .maxByOrNull { TitleNormalizer.score(title, it.title) }
            ?: continue
        val thumb = apiClient.validThumbUrl(best.thumbUrl) ?: continue
        if (thumb == item.thumbUrl) continue
        register(item.copy(thumbUrl = thumb))
        saveRegistryToDisk()
        val ms = System.currentTimeMillis() - startMs
        DiagLogger.log("BORROW", "ok domainId=$domainId borrowedFrom=$source ms=$ms")
        return thumb
      }
      DiagLogger.log("BORROW", "miss domainId=$domainId reason=no-valid-thumb")
      null
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      DiagLogger.log("BORROW", "fail domainId=$domainId err=${e::class.simpleName}")
      null
    }
  }

  /**
   * fix209 workB: details enrich — description/tags/uploader/
   * date/trailer/premium from the video's own page, only when
   * the card is incomplete. Details-page only, after details
   * already emitted (like [borrowPoster]); lists never wait.
   * The enriched item registers + persists, so the next open
   * is instant. Returns the updated Anime, or null when
   * nothing new was learned. Never throws except cancellation.
   */
  suspend fun enrichDetails(
    domainId: Int,
    // fix232: manual «آپدیت» — enrich even a complete
    // card, walk every other source, refresh poster/specs
    // from proven duplicates, and return the card even
    // when nothing changed (the completeness signal).
    forceRefresh: Boolean = false,
  ): Anime? {
    return try {
      val item = lookup(domainId) ?: run {
        val seen = synchronized(lastSeenLock) { lastSeenAnime[domainId] }
        seen?.let { rebuildFromAnime(it) }
      } ?: return null
      // fix230: own page first; when it answers nothing or
      // leaves fields empty, the same video on the NEXT
      // source (sequential, identity-proven, blacklist-
      // checked) fills only the empty fields. Original id,
      // title, source and page URL never move.
      val ownFresh = apiClient.fetchVideoDetails(item)
      var enriched = ownFresh ?: item
      if (forceRefresh ||
        enriched.description.isNullOrBlank() ||
        enriched.tags.isEmpty() ||
        enriched.thumbUrl.isNullOrBlank()
      ) {
        enriched =
          enrichFromDuplicate(enriched, forceRefresh) ?: enriched
      }
      if (enriched == item && !forceRefresh) return null
      // fix232: forced but nothing answered at all (own
      // page down, no duplicate filled anything) — null,
      // so the UI honestly says the check did not finish.
      if (forceRefresh && enriched == item && ownFresh == null) {
        return null
      }
      register(enriched)
      saveRegistryToDisk()
      DiagLogger.log(
        "ENRICH",
        "ok domainId=$domainId source=${item.source} " +
          "desc=${enriched.description != null} " +
          "tags=${enriched.tags.size} " +
          "uploader=${enriched.uploader != null} " +
          "date=${enriched.publishedAtUnix != null} " +
          "trailer=${enriched.isTrailer} " +
          "premium=${enriched.isPremium}",
      )
      enriched.toAnime(domainId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      DiagLogger.log(
        "ENRICH",
        "fail domainId=$domainId err=${e::class.simpleName}",
      )
      null
    }
  }

  /**
   * fix252: title rescue when the registry AND the last-seen
   * card are both gone (details load and manual «آپدیت»
   * alike) — the known card title is searched sequentially
   * on the sex-video sources in order, identity-proven
   * ([TitleNormalizer.isDuplicate]) and blacklist-checked,
   * and the most complete proven version wins (own-page
   * details fetched for the best candidate per source; the
   * walk stops at the first complete version or when the
   * 60 s budget ends). The winner registers with its real
   * source/page identity and returns under the REQUESTED
   * [domainId], so history/progress stay keyed to the card
   * the user opened. Null when nothing proven answered —
   * a different video is never substituted. Never throws
   * except cancellation.
   */
  suspend fun rescueDetailsByTitle(
    domainId: Int,
    knownTitle: String,
    knownPosterUrl: String? = null,
  ): Anime? {
    val title = knownTitle.trim()
    if (title.isBlank() ||
      AnimationBlacklist.isBlockedText(title)
    ) {
      return null
    }
    return try {
      fun completeness(item: SexVideoItem): Int {
        var score = 0
        if (!apiClient.validThumbUrl(item.thumbUrl).isNullOrBlank()) {
          score += 4
        }
        if (!item.description.isNullOrBlank()) score += 4
        if (item.tags.isNotEmpty()) score += 2
        if (item.uploader != null) score += 1
        if (item.publishedAtUnix != null) score += 1
        if (item.durationSeconds != null) score += 1
        return score
      }
      fun isComplete(item: SexVideoItem): Boolean =
        !apiClient.validThumbUrl(item.thumbUrl).isNullOrBlank() &&
          !item.description.isNullOrBlank() &&
          item.tags.isNotEmpty()
      val deadlineMs = System.currentTimeMillis() + 60_000L
      var best: SexVideoItem? = null
      for (source in SexVideoSource.entries) {
        if (best?.let { isComplete(it) } == true) break
        val budget =
          minOf(20_000L, deadlineMs - System.currentTimeMillis())
        if (budget <= 0L) break
        val candidates =
          withTimeoutOrNull(budget) {
            apiClient.searchSource(source, title)
          } ?: continue
        val proven =
          candidates
            .filter { candidate ->
              candidate.pageUrl.isNotBlank() &&
                !AnimationBlacklist.isBlockedText(candidate.title) &&
                !AnimationBlacklist.isBlockedTags(candidate.tags) &&
                TitleNormalizer.isDuplicate(title, candidate.title)
            }
            .maxByOrNull { TitleNormalizer.score(title, it.title) }
            ?: continue
        val detailBudget =
          minOf(20_000L, deadlineMs - System.currentTimeMillis())
        val detailed =
          if (detailBudget > 0L) {
            withTimeoutOrNull(detailBudget) {
              apiClient.fetchVideoDetails(proven)
            } ?: proven
          } else {
            proven
          }
        if (AnimationBlacklist.isBlockedText(detailed.title) ||
          AnimationBlacklist.isBlockedTags(detailed.tags)
        ) {
          continue
        }
        val cleaned =
          detailed.copy(
            tags = AnimationBlacklist.cleanTags(detailed.tags),
          )
        if (AnimationBlacklist.isBlockedTags(cleaned.tags)) continue
        val currentBest = best
        if (currentBest == null ||
          completeness(cleaned) > completeness(currentBest)
        ) {
          best = cleaned
        }
      }
      val winner = best ?: return null
      val withPoster =
        if (apiClient.validThumbUrl(winner.thumbUrl).isNullOrBlank()) {
          winner.copy(
            thumbUrl = apiClient.validThumbUrl(knownPosterUrl),
          )
        } else {
          winner
        }
      val registered = register(withPoster)
      saveRegistryToDisk()
      rememberAnime(listOf(registered.item.toAnime(domainId)))
      DiagLogger.log(
        "RESCUE252",
        "sexvideo id=$domainId ok source=${winner.source}",
      )
      registered.item.toAnime(domainId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      DiagLogger.log(
        "RESCUE252",
        "sexvideo id=$domainId fail err=${e::class.simpleName}",
      )
      null
    }
  }

  /**
   * fix230: sequential duplicate enrich — other sources in
   * order, first identity-proven duplicate whose own page
   * fills an empty field wins; merged tags are blacklist-
   * cleaned and re-checked. 20 s per source, 60 s total.
   * Null when no source filled anything.
   */
  private suspend fun enrichFromDuplicate(
    item: SexVideoItem,
    forceRefresh: Boolean = false,
  ): SexVideoItem? {
    val title = item.title.trim()
    if (title.isBlank() ||
      AnimationBlacklist.isBlockedText(title) ||
      AnimationBlacklist.isBlockedTags(item.tags)
    ) {
      return null
    }
    val deadlineMs = System.currentTimeMillis() + 60_000L
    var current = item
    for (source in SexVideoSource.entries) {
      if (source == item.source) continue
      // fix232: forced refresh walks every source; the
      // background path still stops once complete.
      if (!forceRefresh &&
        !current.description.isNullOrBlank() &&
        current.tags.isNotEmpty() &&
        !current.thumbUrl.isNullOrBlank()
      ) {
        break
      }
      val budget =
        minOf(20_000L, deadlineMs - System.currentTimeMillis())
      if (budget <= 0L) break
      val candidates =
        withTimeoutOrNull(budget) {
          apiClient.searchSource(source, title)
        } ?: continue
      val best =
        candidates
          .filter { candidate ->
            candidate.pageUrl != item.pageUrl &&
              !AnimationBlacklist.isBlockedText(candidate.title) &&
              !AnimationBlacklist.isBlockedTags(candidate.tags) &&
              TitleNormalizer.isDuplicate(title, candidate.title)
          }
          .maxByOrNull { TitleNormalizer.score(title, it.title) }
          ?: continue
      val detailBudget =
        minOf(20_000L, deadlineMs - System.currentTimeMillis())
      if (detailBudget <= 0L) break
      val duplicate =
        withTimeoutOrNull(detailBudget) {
          apiClient.fetchVideoDetails(best)
        } ?: best
      if (AnimationBlacklist.isBlockedText(duplicate.title) ||
        AnimationBlacklist.isBlockedTags(duplicate.tags)
      ) {
        continue
      }
      val mergedTags =
        if (forceRefresh) {
          AnimationBlacklist.cleanTags(current.tags + duplicate.tags)
        } else if (current.tags.isEmpty()) {
          AnimationBlacklist.cleanTags(duplicate.tags)
        } else {
          current.tags
        }
      if (AnimationBlacklist.isBlockedTags(mergedTags)) continue
      // fix232: forced refresh takes the proven duplicate's
      // fresh poster/specs when present; background only
      // fills empty fields. Id/title/source/pageUrl and
      // the blacklist checks above never move.
      current =
        current.copy(
          thumbUrl =
            if (forceRefresh) {
              apiClient.validThumbUrl(duplicate.thumbUrl)
                ?: current.thumbUrl?.takeIf { it.isNotBlank() }
            } else {
              current.thumbUrl?.takeIf { it.isNotBlank() }
                ?: apiClient.validThumbUrl(duplicate.thumbUrl)
            },
          description =
            if (forceRefresh) {
              duplicate.description?.takeIf { it.isNotBlank() }
                ?: current.description?.takeIf { it.isNotBlank() }
            } else {
              current.description?.takeIf { it.isNotBlank() }
                ?: duplicate.description?.takeIf { it.isNotBlank() }
            },
          tags = mergedTags,
          uploader =
            if (forceRefresh) {
              duplicate.uploader ?: current.uploader
            } else {
              current.uploader ?: duplicate.uploader
            },
          publishedAtUnix =
            if (forceRefresh) {
              duplicate.publishedAtUnix ?: current.publishedAtUnix
            } else {
              current.publishedAtUnix ?: duplicate.publishedAtUnix
            },
          durationSeconds =
            if (forceRefresh) {
              duplicate.durationSeconds ?: current.durationSeconds
            } else {
              current.durationSeconds ?: duplicate.durationSeconds
            },
          views = maxOf(current.views, duplicate.views),
        )
    }
    return current.takeIf { it != item }
  }

  /**
   * Resolve one sex video to playable links. The video's own source
   * first (fresh signed MP4s from its page, fetched seconds before
   * playback), then the same title on the next sources in order.
   * Sex videos are single videos, so [episodeNumber] is always 1 and
   * is accepted for signature compatibility only.
   *
   * 1.0.51: proven-dead marking. A video is marked dead ONLY when a
   * FULL resolve attempt fails with [NetworkFailure.NotAvailableInAnySource]
   * AND the own source was attempted and answered "gone"
   * ([LinkAttempt.NoLinks] with notFound — HTTP 404) AND no attempt
   * anywhere in this call failed transiently (network/timeout/proxy/
   * rate-limit/server/parse — see [LinkAttempt.Transient]). A page
   * that answers 200 but yields no links is deliberately NOT proof:
   * a stale link parser produces exactly that signal (RedTube 1.0.49),
   * and all eight sources 404 a removed video (live probe 2026-12-04),
   * so a 404 is the reliable death signal. This is NOT the rejected
   * 1.0.28 Fix 5 (hide on ANY playback failure — transient failures
   * would empty the lists): here only a proven death hides anything,
   * and a later successful resolve un-marks the id (see below).
   */
  suspend fun resolveStreams(
    anime: Anime,
    @Suppress("UNUSED_PARAMETER") episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult> {
    return try {
      val item = lookup(anime.id) ?: rebuildFromAnime(anime)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val attempted = ArrayList<StreamingSource>()
      var sawTransient = false
      var ownProvenGone = false
      var ownAttempted = false
      // Own source first.
      val ownSource = item.source.toStreamingSource()
      if (ownSource !in excludedSources) {
        ownAttempted = true
        attempted.add(ownSource)
        when (val own = trySource(item, ownSource, attempted)) {
          is LinkAttempt.Ok -> {
            unmarkDead(anime.id)
            DiagLogger.log("RESOLVE", "domainId=${anime.id} source=$ownSource result=ok")
            return own.result
          }
          is LinkAttempt.NoLinks -> {
            // 404 = the video is gone from its own source; an empty
            // page (no links) is NOT proof — see the KDoc above.
            if (own.notFound) ownProvenGone = true
            DiagLogger.log(
              "RESOLVE",
              "domainId=${anime.id} source=$ownSource result=${if (own.notFound) "not-found" else "no-links"}",
            )
          }
          is LinkAttempt.Transient -> {
            sawTransient = true
            DiagLogger.log(
              "RESOLVE",
              "domainId=${anime.id} source=$ownSource result=error:${own.failure::class.simpleName}",
            )
          }
        }
      }
      // Cross-source fallback: same title, identity-proven, in order.
      for (source in SexVideoSource.entries) {
        if (source == item.source) continue
        val streamingSource = source.toStreamingSource()
        if (streamingSource in excludedSources) continue
        attempted.add(streamingSource)
        // fix228: 20 s per source in the chain; a timeout
        // is transient, exactly like a failed search.
        val (candidates, searchFailed) =
          withTimeoutOrNull(20_000L) {
            apiClient.searchSourceOutcome(source, anime.displayTitle)
          } ?: (emptyList<SexVideoItem>() to true)
        if (searchFailed) {
          // A failed search is transient — it proves nothing about
          // this video, and it blocks the dead marking below.
          sawTransient = true
          DiagLogger.log("RESOLVE", "domainId=${anime.id} source=$streamingSource search=error")
          continue
        }
        if (candidates.isEmpty()) {
          DiagLogger.log("RESOLVE", "domainId=${anime.id} source=$streamingSource search=empty")
          continue
        }
        // fix209 workB: a trailer/premium duplicate never
        // stands in for the full video when a full duplicate
        // exists on this source.
        val duplicates =
          candidates.filter {
            TitleNormalizer.isDuplicate(anime.displayTitle, it.title)
          }
        val best =
          duplicates
            .filter { !it.isTrailer && !isTrailerTitle(it.title) && !it.isPremium }
            .maxByOrNull { TitleNormalizer.score(anime.displayTitle, it.title) }
            ?: duplicates.maxByOrNull {
              TitleNormalizer.score(anime.displayTitle, it.title)
            }
        if (best == null) {
          DiagLogger.log("RESOLVE", "domainId=${anime.id} source=$streamingSource search=no-match")
          continue
        }
        when (val attempt = trySource(best, streamingSource, attempted)) {
          is LinkAttempt.Ok -> {
            unmarkDead(anime.id)
            DiagLogger.log("RESOLVE", "domainId=${anime.id} source=$streamingSource result=ok")
            return attempt.result
          }
          is LinkAttempt.NoLinks -> {
            DiagLogger.log(
              "RESOLVE",
              "domainId=${anime.id} source=$streamingSource result=${if (attempt.notFound) "not-found" else "no-links"}",
            )
          }
          is LinkAttempt.Transient -> {
            sawTransient = true
            DiagLogger.log(
              "RESOLVE",
              "domainId=${anime.id} source=$streamingSource result=error:${attempt.failure::class.simpleName}",
            )
          }
        }
      }
      // Dead rule: a full attempt, own source proven gone, and not a
      // single transient failure anywhere — the video is gone from
      // its source and no other source has it. Anything else leaves
      // the video in the lists (it may come back, or the failure was
      // the network's, not the video's).
      val dead = ownAttempted && ownProvenGone && !sawTransient
      if (dead) markDead(anime.id)
      DiagLogger.log("RESOLVE", "domainId=${anime.id} result=not-available dead=$dead")
      NetworkResult.Error(NetworkFailure.NotAvailableInAnySource())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.51: one link attempt's outcome, so the dead-video proof can
   * tell "this video is gone" apart from "the network failed".
   * [NoLinks] is the page answering with no playable links — with
   * [notFound] true when the page 404'd (the video is gone from its
   * source; all eight sources 404 a removed video, live probe
   * 2026-12-04) and false when the page answered 200 but yielded no
   * links (ambiguous: a stale link parser produces exactly that —
   * RedTube 1.0.49 — so it is NOT death proof on its own).
   * [Transient] is everything else: timeout, no internet, rate
   * limit, server errors, parse errors, unknown.
   */
  private sealed interface LinkAttempt {
    data class Ok(val result: NetworkResult.Success<ResolvedStreamsResult>) : LinkAttempt
    data class NoLinks(val notFound: Boolean) : LinkAttempt
    data class Transient(val failure: NetworkFailure) : LinkAttempt
  }

  private suspend fun trySource(
    item: SexVideoItem,
    source: StreamingSource,
    attempted: List<StreamingSource>,
  ): LinkAttempt {
    return try {
      val capped =
        withTimeoutOrNull(20_000L) {
          apiClient.fetchVideoLinks(item)
        }
          ?: return LinkAttempt.Transient(
            NetworkFailure.SourceUnavailable(),
          )
      when (val result = capped) {
        is NetworkResult.Error ->
          when (result.failure) {
            is NetworkFailure.NotFound -> LinkAttempt.NoLinks(notFound = true)
            is NetworkFailure.SourceUnavailable -> LinkAttempt.NoLinks(notFound = false)
            else -> LinkAttempt.Transient(result.failure)
          }
        is NetworkResult.Success -> {
          val links =
            result.data.map { link ->
              StreamLink(
                url = link.url,
                qualityLabel = link.qualityLabel,
                isDirectHlsOrVideo = true,
                audioType = StreamAudioType.PERSIAN_SUB,
                source = source,
                headers =
                  mapOf(
                    "Referer" to item.source.baseUrl + "/",
                    "User-Agent" to CHROME_USER_AGENT,
                  ),
                matchedTitle = item.title,
                // MP4s download; HLS manifests do not (like HStream).
                downloadUrl = link.url.takeIf { link.isDirectMp4 },
                subtitleUrl = null,
                audioLanguage = null,
              )
            }
          if (links.isEmpty()) LinkAttempt.NoLinks(notFound = false)
          else {
            LinkAttempt.Ok(
              NetworkResult.Success(
                ResolvedStreamsResult(
                  links = links,
                  activeSource = source,
                  attemptedSources = attempted.toList(),
                ),
              ),
            )
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      LinkAttempt.Transient(NetworkFailure.Unknown(e))
    }
  }

  // ------------------------------------------------------------------
  // Registry: domain ids, memory + disk
  // ------------------------------------------------------------------

  /**
   * Sink for the client's background title batches: the
   * strengthened cards register first (registry + last-seen
   * hold the strong title from then on, details included),
   * then the caller's patch callback runs. Disk is not
   * rewritten per batch; the next final page write carries
   * the strong titles with it.
   */
  private fun titleUpdateSink(
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): (List<SexVideoItem>) -> Unit =
    { updated ->
      val animes =
        registerAll(updated, saveDisk = false)
          .map { it.toAnime() }
          .also { rememberAnime(it) }
      if (animes.isNotEmpty()) onTitlesUpdated?.invoke(animes)
    }

  /**
   * Registry-strong titles over a cached page's stale copies.
   * fix218: registry posters too — a RedTube card whose
   * og:image enrichment landed after this page was cached
   * keeps a null cover in the cached copy; the registry
   * (titleUpdateSink registered the patched item) has it.
   */
  private fun refreshedTitles(animes: List<Anime>): List<Anime> {
    if (animes.none {
        AdultTitles.isWeak(it.displayTitle) ||
          it.coverImageUrl.isNullOrBlank()
      }
    ) {
      return animes
    }
    val cards = registryCardsFor(animes.map { it.id })
    return animes.map { old ->
      val card = cards[old.id]
      val title = card?.displayTitle?.takeIf { it.isNotBlank() }
      val cover =
        if (old.coverImageUrl.isNullOrBlank()) {
          card?.coverImageUrl?.takeIf { it.isNotBlank() }
        } else {
          null
        }
      if ((title == null || title == old.displayTitle) &&
        cover == null
      ) {
        old
      } else {
        old.copy(
          displayTitle = title ?: old.displayTitle,
          romajiTitle = title ?: old.romajiTitle,
          coverImageUrl = cover ?: old.coverImageUrl,
          episodes =
            if (cover == null) {
              old.episodes
            } else {
              old.episodes.map { episode ->
                if (episode.thumbnailUrl.isNullOrBlank()) {
                  episode.copy(thumbnailUrl = cover)
                } else {
                  episode
                }
              }
            },
        )
      }
    }
  }

  /**
   * A cached page returns at once with registry titles;
   * every card still weak after that joins the background
   * strengthening pass for THIS caller (the original pass
   * may still be running, or may have patched a screen the
   * user already left). Session-cached results cost no
   * new request.
   */
  private fun refreshCachedTitles(
    animes: List<Anime>,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): List<Anime> {
    val refreshed = refreshedTitles(animes)
    strengthenWeakInBackground(refreshed, onTitlesUpdated)
    return refreshed
  }

  private fun refreshCachedFeeds(
    feeds: SexVideoHomeFeeds,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): SexVideoHomeFeeds {
    val refreshed =
      SexVideoHomeFeeds(
        trending = refreshedTitles(feeds.trending),
        newest = refreshedTitles(feeds.newest),
        topRated = refreshedTitles(feeds.topRated),
        fullVideo = refreshedTitles(feeds.fullVideo),
        brazzers = refreshedTitles(feeds.brazzers),
      )
    strengthenWeakInBackground(
      refreshed.trending + refreshed.newest + refreshed.topRated +
        refreshed.fullVideo + refreshed.brazzers,
      onTitlesUpdated,
    )
    return refreshed
  }

  private fun strengthenWeakInBackground(
    animes: List<Anime>,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ) {
    // fix218: posterless cards join too — the client's
    // RedTube og:image pass runs off the same call (other
    // sources' null thumbs cost no request there).
    val weakItems =
      animes
        .filter {
          AdultTitles.isWeak(it.displayTitle) ||
            it.coverImageUrl.isNullOrBlank()
        }
        .distinctBy { it.id }
        .mapNotNull { lookup(it.id) }
    if (weakItems.isNotEmpty()) {
      apiClient.strengthenTitlesInBackground(
        weakItems,
        titleUpdateSink(onTitlesUpdated),
      )
    }
  }

  /** Register all five home rows (staged snapshots skip disk). */
  private fun registerFeeds(
    feeds: SexVideoFeeds,
    saveDisk: Boolean,
  ): SexVideoHomeFeeds {
    val homeFeeds =
      SexVideoHomeFeeds(
        trending =
          registerAll(feeds.trending, saveDisk).map { it.toAnime() },
        newest =
          registerAll(feeds.newest, saveDisk).map { it.toAnime() },
        topRated =
          registerAll(feeds.topRated, saveDisk).map { it.toAnime() },
        fullVideo =
          registerAll(feeds.fullVideo, saveDisk).map { it.toAnime() },
        brazzers =
          registerAll(feeds.brazzers, saveDisk).map { it.toAnime() },
      )
    // 1.0.49: remember for the fetchDetails fallback (Fix 2a).
    rememberAnime(
      homeFeeds.trending + homeFeeds.newest + homeFeeds.topRated +
        homeFeeds.fullVideo + homeFeeds.brazzers,
    )
    return homeFeeds
  }

  /**
   * Registers [items], returning them with their final domain
   * ids. Staged snapshots pass saveDisk=false — the final
   * page writes the registry once, not once per source.
   */
  private fun registerAll(
    items: List<SexVideoItem>,
    saveDisk: Boolean = true,
  ): List<RegisteredVideo> =
    synchronized(registryLock) {
      registerAllLocked(items, saveDisk)
    }

  private fun registerAllLocked(
    items: List<SexVideoItem>,
    saveDisk: Boolean,
  ): List<RegisteredVideo> {
    val out = ArrayList<RegisteredVideo>(items.size)
    for (item in items) {
      val registered = register(item)
      // 1.0.51: proven-dead videos never reach any list again — this
      // is the ONE filter point for all six list paths above
      // (feeds, search, search pages, feed pages). Filtered AFTER
      // register() because only it knows the final domain id (hash
      // collisions nudge it down). The item stays registered, so
      // details + retry from history still work and a later
      // successful resolve un-marks it.
      if (isDead(registered.domainId)) continue
      out.add(registered)
    }
    if (saveDisk) saveRegistryToDisk()
    return out
  }

  private fun register(item: SexVideoItem): RegisteredVideo =
    synchronized(registryLock) { registerLocked(item) }

  private fun registerLocked(item: SexVideoItem): RegisteredVideo {
    // Disk first (see AdultResolver): minting before the persisted
    // registry loads lets a new video take a persisted video's id.
    loadRegistryFromDisk()
    // Stable identity: same pageUrl keeps its first handed id
    // (see AdultResolver.registerFallbackLocked).
    val stableId =
      registry.entries.firstOrNull { it.value.pageUrl == item.pageUrl }?.key
    val baseId = SourceIds.sexVideoDomainId(item.source, item.rawId)
    var domainId = stableId ?: baseId
    // Hash collision with a DIFFERENT video: nudge inside the
    // sex-video range only (never into the hentai range) until
    // the id is free (or already this video). Bounded: the range
    // holds ~6M ids and a list holds hundreds.
    var guard = 0
    while (registry[domainId]?.pageUrl != null && registry[domainId]?.pageUrl != item.pageUrl && guard < 10_000) {
      domainId =
        SourceIds.nudgedId(
          domainId,
          SourceIds.SEXVIDEO_BASE,
          SourceIds.SEXVIDEO_RANGE,
        )
      guard++
    }
    // 1.0.49 (Fix 1b): a fresh item with NO thumb must never clobber
    // the thumb already registered for this video — the borrow
    // (borrowPoster) only survives a restart + feed refresh if the
    // null from the next fetch cannot wipe it. A fresh VALID thumb
    // still replaces the old one; only null-clobbers-non-null is
    // blocked. After the collision loop above, registry[domainId]
    // is either empty or THIS video, so borrowing its thumb is safe.
    // The EFFECTIVE item is stored and returned, so callers (and
    // rebuildFromAnime) see the kept thumb, not the null.
    val existing = registry[domainId]
    var effective = item
    if (existing != null && existing.pageUrl == item.pageUrl) {
      // A weak fresh title never clobbers a stronger known
      // one (same rule as the thumb below).
      effective =
        effective.copy(
          title = AdultTitles.better(effective.title, existing.title),
        )
    }
    // fix209 workB: enriched details survive a fresh card
    // (same rule as the thumb below); trailer is also derived
    // from the title here, the one choke point of every list.
    if (existing != null && existing.pageUrl == item.pageUrl) {
      effective =
        effective.copy(
          description = effective.description ?: existing.description,
          uploader = effective.uploader ?: existing.uploader,
          publishedAtUnix =
            effective.publishedAtUnix ?: existing.publishedAtUnix,
          tags = effective.tags.ifEmpty { existing.tags },
          isTrailer = effective.isTrailer || existing.isTrailer,
          isPremium = effective.isPremium || existing.isPremium,
        )
    }
    if (!effective.isTrailer && isTrailerTitle(effective.title)) {
      effective = effective.copy(isTrailer = true)
    }
    if (effective.thumbUrl.isNullOrBlank()) {
      existing?.thumbUrl?.takeIf { it.isNotBlank() }?.let {
        effective = effective.copy(thumbUrl = it)
      }
    }
    // Last free title fix on every list path: the URL slug.
    if (AdultTitles.isWeak(effective.title)) {
      val slug =
        AdultTitles.slugTitle(effective.pageUrl)
          ?.takeIf { !AdultTitles.isBlockedCandidate(it) }
      effective =
        effective.copy(
          title = AdultTitles.better(effective.title, slug),
        )
    }
    registry[domainId] = effective
    // Cap: drop the eldest entries (insertion-ordered map).
    while (registry.size > REGISTRY_MAX_ITEMS) {
      registry.remove(registry.keys.first())
    }
    return RegisteredVideo(item = effective, domainId = domainId)
  }

  private fun lookup(domainId: Int): SexVideoItem? =
    synchronized(registryLock) {
      registry[domainId]?.let { return@synchronized it }
      loadRegistryFromDisk()
      registry[domainId]
    }

  /**
   * Rebuilds a video item from the Anime itself: the episode carries
   * the page URL ([Episode.externalSiteUrl]), the source comes from
   * its host and the raw id from the URL. The rebuilt item is
   * registered, so later lookups find it.
   */
  private fun rebuildFromAnime(anime: Anime): SexVideoItem? {
    val pageUrl =
      anime.episodes.firstOrNull()?.externalSiteUrl?.trim().orEmpty()
    if (pageUrl.isBlank()) return null
    val source =
      SexVideoSource.entries.firstOrNull { pageUrl.startsWith(it.baseUrl) }
        ?: return null
    val rawId = rawIdFromPageUrl(source, pageUrl) ?: return null
    val item =
      SexVideoItem(
        source = source,
        rawId = rawId,
        title = anime.displayTitle,
        pageUrl = pageUrl,
        thumbUrl = anime.coverImageUrl,
        durationSeconds = anime.durationMinutes?.times(60),
        views = anime.popularity.toLong(),
        ratingPercent = anime.averageScore,
        publishedAtUnix = anime.publishedAtUnix,
        tags = anime.genres,
        description = anime.description,
        uploader = anime.uploaderName,
        isTrailer = anime.isTrailer,
        isPremium = anime.isPremium,
      )
    val registered = register(item)
    saveRegistryToDisk()
    // 1.0.49: return the EFFECTIVE registered item — register() may
    // have kept an earlier (borrowed) thumb over this item's null,
    // and the caller must see the thumb the registry actually holds.
    return registered.item
  }

  private fun rawIdFromPageUrl(source: SexVideoSource, pageUrl: String): String? {
    return when (source) {
      SexVideoSource.PORNHUB ->
        Regex("viewkey=([0-9a-zA-Z]+)").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.REDTUBE ->
        pageUrl.trimEnd('/').substringAfterLast('/').takeIf { it.all { c -> c.isDigit() } }
      SexVideoSource.EPORNER ->
        Regex("/video-([0-9A-Za-z]+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.HQPORNER ->
        Regex("/hdporn/(\\d+)-").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.FREEPORNVIDEOS ->
        Regex("/videos/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.XVIDEOS ->
        Regex("/video\\.([^/]+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.XNXX ->
        Regex("/video-([^/]+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.XHAMSTER ->
        pageUrl.trimEnd('/').substringAfterLast('-').takeIf { it.isNotBlank() }
      SexVideoSource.PORNTREX ->
        Regex("/video/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.YOUJIZZ ->
        Regex("/videos/.+-(\\d+)\\.html").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.TUBE8 ->
        Regex("/porn-video/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.THUMBZILLA ->
        Regex("/watch/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
      SexVideoSource.TNAFLIX ->
        Regex("/video(\\d+)").find(pageUrl)?.groupValues?.getOrNull(1)
    }?.takeIf { it.isNotBlank() }
  }

  private fun loadRegistryFromDisk() {
    if (registryLoadedFromDisk) return
    registryLoadedFromDisk = true
    val dir = cacheDir ?: return
    try {
      val file = File(dir, REGISTRY_CACHE_FILE)
      if (!file.exists()) return
      val arr = JSONArray(file.readText())
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val source =
          runCatching { SexVideoSource.valueOf(obj.optString("source")) }.getOrNull()
            ?: continue
        val pageUrl = obj.optString("pageUrl")
        val rawId = obj.optString("rawId")
        if (pageUrl.isBlank() || rawId.isBlank()) continue
        val item =
          SexVideoItem(
            source = source,
            rawId = rawId,
            title = obj.optString("title"),
            pageUrl = pageUrl,
            thumbUrl = obj.optString("thumbUrl").takeIf { it.isNotBlank() },
            durationSeconds = obj.optInt("durationSeconds", 0).takeIf { it > 0 },
            views = obj.optLong("views", 0L),
            ratingPercent = obj.optInt("ratingPercent", -1).takeIf { it >= 0 },
            publishedAtUnix = obj.optLong("publishedAtUnix", 0L).takeIf { it > 0 },
            tags = obj.optJSONArray("tags")?.let { tagsArr ->
              (0 until tagsArr.length()).mapNotNull { tagsArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } ?: emptyList(),
            description =
              obj.optString("description").takeIf { it.isNotBlank() },
            uploader =
              obj.optString("uploader").takeIf { it.isNotBlank() },
            isTrailer = obj.optBoolean("isTrailer", false),
            isPremium = obj.optBoolean("isPremium", false),
          )
        // Disk entries re-register under their stored domain id when
        // free, so ids stay stable across restarts.
        val domainId = obj.optInt("domainId", 0)
        if (domainId != 0 && registry[domainId] == null) {
          registry[domainId] = item
        } else {
          register(item)
        }
      }
    } catch (_: Exception) {
      // A corrupt cache is simply ignored — fresh fetches rebuild it.
    }
  }

  private fun saveRegistryToDisk() {
    val dir = cacheDir ?: return
    try {
      dir.mkdirs()
      val arr = JSONArray()
      for ((domainId, item) in registry) {
        val obj = JSONObject()
        obj.put("domainId", domainId)
        obj.put("source", item.source.name)
        obj.put("rawId", item.rawId)
        obj.put("title", item.title)
        obj.put("pageUrl", item.pageUrl)
        obj.put("thumbUrl", item.thumbUrl ?: "")
        obj.put("durationSeconds", item.durationSeconds ?: 0)
        obj.put("views", item.views)
        obj.put("ratingPercent", item.ratingPercent ?: -1)
        obj.put("publishedAtUnix", item.publishedAtUnix ?: 0L)
        val tagsArr = JSONArray()
        item.tags.forEach { tagsArr.put(it) }
        obj.put("tags", tagsArr)
        obj.put("description", item.description ?: "")
        obj.put("uploader", item.uploader ?: "")
        obj.put("isTrailer", item.isTrailer)
        obj.put("isPremium", item.isPremium)
        arr.put(obj)
      }
      File(dir, REGISTRY_CACHE_FILE).writeText(arr.toString())
    } catch (_: Exception) {
      // Disk cache is best effort; memory still works.
    }
  }

  // ------------------------------------------------------------------
  // Proven-dead set: domain ids, memory + disk (1.0.51)
  // ------------------------------------------------------------------

  private fun loadDeadFromDisk() {
    if (deadLoadedFromDisk) return
    deadLoadedFromDisk = true
    val dir = cacheDir ?: return
    try {
      val file = File(dir, DEAD_CACHE_FILE)
      if (!file.exists()) return
      val arr = JSONArray(file.readText())
      for (i in 0 until arr.length()) {
        val id = arr.optInt(i, 0)
        if (id != 0) deadIds.add(id)
      }
    } catch (_: Exception) {
      // A corrupt dead set is simply ignored — worst case a dead
      // video shows once more and is re-marked on the next failed
      // resolve.
    }
  }

  private fun saveDeadToDisk() {
    val dir = cacheDir ?: return
    try {
      dir.mkdirs()
      val arr = JSONArray()
      for (id in deadIds) arr.put(id)
      File(dir, DEAD_CACHE_FILE).writeText(arr.toString())
    } catch (_: Exception) {
      // Best effort; memory still works for the session.
    }
  }

  /** True when this domain id was proven dead (see [markDead]). */
  private fun isDead(domainId: Int): Boolean {
    loadDeadFromDisk()
    return domainId in deadIds
  }

  /**
   * 1.0.51: mark a video dead — ONLY called from [resolveStreams]
   * when the dead rule proved it (full attempt, own source 404'd,
   * no transient anywhere). The id stays out of every list until a
   * later successful resolve un-marks it ([unmarkDead]).
   */
  private fun markDead(domainId: Int) {
    loadDeadFromDisk()
    if (deadIds.add(domainId)) {
      while (deadIds.size > DEAD_MAX_ITEMS) {
        deadIds.remove(deadIds.first())
      }
      saveDeadToDisk()
    }
  }

  /** A dead-marked video resolved fine after all — it came back. */
  private fun unmarkDead(domainId: Int) {
    loadDeadFromDisk()
    if (deadIds.remove(domainId)) {
      saveDeadToDisk()
      DiagLogger.log("RESOLVE", "domainId=$domainId result=unmarked")
    }
  }

  // ------------------------------------------------------------------
  // Mapping to the shared Anime model
  // ------------------------------------------------------------------

  private data class RegisteredVideo(
    val item: SexVideoItem,
    val domainId: Int,
  )

  private fun RegisteredVideo.toAnime(): Anime = item.toAnime(domainId)

  private fun SexVideoItem.toAnime(domainId: Int = SourceIds.sexVideoDomainId(source, rawId)): Anime {
    val country =
      SexVideoGenres.COUNTRIES.firstOrNull { country ->
        SexVideoGenres.mentionsCountry(tags, title, country.term)
      }?.persianName
    return Anime(
      id = domainId,
      romajiTitle = title,
      displayTitle = title,
      description = description,
      episodesCount = 1,
      durationMinutes = durationSeconds?.div(60),
      averageScore = ratingPercent,
      popularity = views.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
      // 1.0.71: all genres — the details «ژانرها» trigger
      // expands the full list; the old 6-tag cap is gone.
      genres = tags.distinct(),
      countryOfOrigin = country,
      coverImageUrl = thumbUrl,
      durationSeconds = durationSeconds,
      views = views,
      uploaderName = uploader,
      publishedAtUnix = publishedAtUnix,
      isTrailer = isTrailer,
      isPremium = isPremium,
      episodes =
        listOf(
          Episode(
            animeId = domainId,
            episodeNumber = 1,
            title = "",
            thumbnailUrl = thumbUrl,
            // The page URL is the identity: the resolver rebuilds the
            // video from it when the registry misses. It is NOT a
            // title candidate (synonyms stay clean for matching).
            externalSiteUrl = pageUrl,
          ),
        ),
    )
  }

  private companion object {
    const val FEEDS_CACHE_KEY = "feeds"
    const val PAGE_CACHE_TTL_MS = 5L * 60L * 1000L
    // fix212: incomplete page (cut source) cache TTL.
    const val INCOMPLETE_PAGE_TTL_MS = 60L * 1000L
    const val MAX_CACHED_PAGES = 24
    const val PREFETCH_DELAY_MS = 1_500L
    const val REGISTRY_CACHE_FILE = "sexvideo_registry.json"
    const val DEAD_CACHE_FILE = "sexvideo_dead.json"
    // 1.0.51: dead ids are bare ints (~10 bytes each in JSON), so
    // 5,000 entries is ~50 KB — far more than any real dead count.
    // Evicting the eldest only ever re-shows a dead video once; the
    // next failed resolve re-marks it.
    // 1.0.49 (Fix 2c): 500 -> 2,000. Each registry entry is a title
    // + a few URLs, roughly 1 KB, so 2,000 entries is ~2 MB — a
    // small price for far fewer evictions in a long endless-scroll
    // session. The rebuild fallback (Fix 2a) is the real fix; this
    // is only a secondary guard.
    const val REGISTRY_MAX_ITEMS = 2000
    // 1.0.49 (Fix 2a): same memory argument as the registry cap —
    // each entry is roughly 1 KB, so 2,000 entries is ~2 MB.
    const val LAST_SEEN_MAX_ITEMS = 2000
    const val DEAD_MAX_ITEMS = 5000
  }
}

private fun SexVideoSource.toStreamingSource(): StreamingSource =
  when (this) {
    SexVideoSource.PORNHUB -> StreamingSource.PORNHUB
    SexVideoSource.REDTUBE -> StreamingSource.REDTUBE
    SexVideoSource.EPORNER -> StreamingSource.EPORNER
    SexVideoSource.HQPORNER -> StreamingSource.HQPORNER
    SexVideoSource.FREEPORNVIDEOS -> StreamingSource.FREEPORNVIDEOS
    SexVideoSource.XVIDEOS -> StreamingSource.XVIDEOS
    SexVideoSource.XNXX -> StreamingSource.XNXX
    SexVideoSource.XHAMSTER -> StreamingSource.XHAMSTER
    SexVideoSource.PORNTREX -> StreamingSource.PORNTREX
    SexVideoSource.YOUJIZZ -> StreamingSource.YOUJIZZ
    SexVideoSource.TUBE8 -> StreamingSource.TUBE8
    SexVideoSource.THUMBZILLA -> StreamingSource.THUMBZILLA
    SexVideoSource.TNAFLIX -> StreamingSource.TNAFLIX
  }
