package com.example.data.remote.adult

import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.streaming.TitleCleaner
import com.example.data.remote.streaming.TitleNormalizer
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * fix228: cross-source fallbacks for the adult sections.
 * Every function here runs ONLY on a failure/empty branch
 * of the primary path — the healthy path makes no extra
 * request. Identity proof and the forbidden-content
 * filter are never weakened: candidates come from the
 * same filtered list paths as ordinary cards, and a
 * substitute must prove it is the same title (and, for
 * series, the same episode) before it can play.
 */

private const val CROSS_SOURCE_TIMEOUT_MS = 20_000L

// ------------------------------------------------------------------
// Hentai home / see-all / blank+genre search, when the
// primary catalog is down: the three WordPress sources'
// newest listing (or genre archive) fills the page.
// ------------------------------------------------------------------

private val WP_HENTAI_SOURCES =
  listOf(
    StreamingSource.WATCHHENTAI,
    StreamingSource.HENTAIMAMA,
    StreamingSource.HENTAIGASM,
  )

/** One genre's slug on [source], from the live vocabulary. */
private fun AnimationVocabularyOption.slugFor(
  source: StreamingSource,
): String? =
  when (source) {
    StreamingSource.WATCHHENTAI -> watchHentaiGenreSlug
    StreamingSource.HENTAIMAMA -> hentaiMamaGenreSlug
    StreamingSource.HENTAIGASM -> hentaigasmGenreSlug
    else -> null
  }?.takeIf { it.isNotBlank() }

/**
 * Registered fallback rows for [genres] (empty = newest
 * listing), [pages] pages per source, all sources in
 * parallel with the usual 20 s per-source cap. Several
 * genres intersect by title stem: a row must appear in
 * every genre archive to survive, so the AND is proven
 * by construction, never faked. A genre no source can
 * serve yields an empty list, honestly.
 */
internal suspend fun AdultResolver.wpFallbackRows(
  genres: Set<String>,
  pages: Int,
): List<Anime> {
  val client = animationClient ?: return emptyList()
  return try {
    if (genres.isEmpty()) {
      val items =
        coroutineScope {
          WP_HENTAI_SOURCES.map { source ->
            async {
              withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
                (1..pages).flatMap { page ->
                  client.hentaiWpItems(source, null, page)
                }
              } ?: emptyList()
            }
          }.awaitAll().flatten()
        }
      return registerHentaiWpItems(items)
    }
    // Resolve every genre to its per-source slugs first;
    // one unservable genre empties the whole filter.
    val slugsByGenre = ArrayList<Map<StreamingSource, String>>()
    for (genre in genres) {
      val option =
        withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
          searchAnimationVocabulary(genre)
        }?.firstOrNull {
          AnimationVocabulary.canonicalKey(it.key) ==
            AnimationVocabulary.canonicalKey(genre) ||
            AnimationVocabulary.canonicalKey(it.label) ==
              AnimationVocabulary.canonicalKey(genre)
        } ?: return emptyList()
      val slugs =
        WP_HENTAI_SOURCES.mapNotNull { source ->
          option.slugFor(source)?.let { source to it }
        }.toMap()
      if (slugs.isEmpty()) return emptyList()
      slugsByGenre.add(slugs)
    }
    var kept: List<AnimationItem>? = null
    for (slugs in slugsByGenre) {
      val items =
        coroutineScope {
          slugs.entries.map { (source, slug) ->
            async {
              withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
                (1..pages).flatMap { page ->
                  client.hentaiWpItems(source, slug, page)
                }
              } ?: emptyList()
            }
          }.awaitAll().flatten()
        }
      kept =
        if (kept == null) {
          items
        } else {
          val stems =
            items.map { wpTitleStem(it.title) }.toSet()
          kept.filter { wpTitleStem(it.title) in stems }
        }
      if (kept.isEmpty()) return emptyList()
    }
    registerHentaiWpItems(kept.orEmpty())
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    emptyList()
  }
}

/** Title stem for the multi-genre intersection above. */
private fun wpTitleStem(title: String): String =
  TitleNormalizer.normalizeSearchText(
    TitleNormalizer.stripTrailingNumber(title),
  )

// ------------------------------------------------------------------
// fix234: hentai newest pool — HentaiPlay + the three
// WordPress sources, fetched in parallel with a per-source
// cap, each row keeping its OWN title / poster / episode /
// date / views. Trending never uses this pool while the
// catalog is alive (Hanime views only); when the catalog is
// down, trending is this pool sorted by real card views and
// newest is the same pool sorted by real card dates — the
// two rows are never the same list by construction, and a
// row with no printed views never enters trending.
// ------------------------------------------------------------------

private const val NEWEST_SOURCE_TIMEOUT_MS = 8_000L
private const val NEWEST_POOL_TTL_MS = 5L * 60L * 1000L
private const val NEWEST_POOL_INCOMPLETE_TTL_MS = 60_000L

/**
 * One newest candidate. [stemKey] is the series identity
 * (exact series slug, or episode slug stem); [episodeNumber]
 * is null for a series row. Fields always belong to [anime]
 * itself — merging only orders and dedupes whole rows.
 */
internal data class HentaiDatedRow(
  val anime: Anime,
  val publishedAtUnix: Long?,
  val views: Long,
  val sourceOrder: Int,
  val rank: Int,
  val stemKey: String,
  val episodeNumber: Int?,
)

internal data class HentaiNewestPool(
  val rows: List<HentaiDatedRow>,
  val fromCache: Boolean,
  val complete: Boolean,
)

/** Catalog rows as newest candidates, identity intact. */
internal fun AdultResolver.hanimeDatedRows(
  items: List<HanimeItem>,
): List<HentaiDatedRow> =
  items.mapIndexed { index, item ->
    HentaiDatedRow(
      anime = item.toAnime(),
      publishedAtUnix = item.releasedAtUnix.takeIf { it > 0L },
      views = item.views,
      sourceOrder = 0,
      rank = index,
      stemKey = hentaiUrlSlugStem(item.slug),
      episodeNumber = parseEpisodeNumber(item.slug),
    )
  }

private fun AdultResolver.datedRowOf(
  item: AnimationItem,
  anime: Anime,
  sourceOrder: Int,
  rank: Int,
): HentaiDatedRow {
  val seriesSlug =
    when {
      "/series/" in item.pageUrl ->
        item.pageUrl.substringAfter("/series/").trim('/')
      "/tvshows/" in item.pageUrl ->
        item.pageUrl.substringAfter("/tvshows/").trim('/')
      else -> null
    }
  return HentaiDatedRow(
    anime = anime,
    publishedAtUnix = item.publishedAtUnix,
    views = item.views,
    sourceOrder = sourceOrder,
    rank = rank,
    stemKey =
      seriesSlug?.lowercase()?.takeIf { it.isNotBlank() }
        ?: hentaiUrlSlugStem(item.pageUrl),
    episodeNumber =
      if (seriesSlug != null) null
      else item.episodeNumber.coerceAtLeast(1),
  )
}

/**
 * The pool, cached 5 min when every source answered (60 s
 * when one was cut/empty, never cached empty). Sources run
 * in parallel, each capped at [NEWEST_SOURCE_TIMEOUT_MS];
 * a timed-out or failing source contributes nothing and
 * never stalls or fails the row.
 */
internal suspend fun AdultResolver.hentaiNewestPool(
  forceRefresh: Boolean,
): HentaiNewestPool {
  if (!forceRefresh) {
    synchronized(hentaiNewestPoolLock) {
      val cached = hentaiNewestPoolCache
      if (cached != null &&
        System.currentTimeMillis() - hentaiNewestPoolCachedAtMs <
        hentaiNewestPoolTtlMs
      ) {
        return cached.copy(fromCache = true)
      }
    }
  }
  val perSource: List<Pair<List<HentaiDatedRow>, Boolean>> =
    try {
      coroutineScope {
        val jobs =
          WP_HENTAI_SOURCES.mapIndexed { index, source ->
            async {
              val items =
                try {
                  withTimeoutOrNull(NEWEST_SOURCE_TIMEOUT_MS) {
                    animationClient?.hentaiWpItems(source, null, 1)
                  }
                } catch (e: CancellationException) {
                  throw e
                } catch (_: Exception) {
                  null
                }
              if (items.isNullOrEmpty()) {
                emptyList<HentaiDatedRow>() to false
              } else {
                registerHentaiWpItemPairs(items, saveDisk = false)
                  .mapIndexed { rank, (item, anime) ->
                    datedRowOf(item, anime, index + 1, rank)
                  } to true
              }
            }
          } + async {
            val episodes =
              try {
                withTimeoutOrNull(NEWEST_SOURCE_TIMEOUT_MS) {
                  when (
                    val result = hentaiPlayClient?.fetchLatestEpisodes(1)
                  ) {
                    is NetworkResult.Success -> result.data
                    else -> null
                  }
                }
              } catch (e: CancellationException) {
                throw e
              } catch (_: Exception) {
                null
              }
            val clean =
              episodes.orEmpty().filter {
                !AnimationBlacklist.isBlockedText(it.title)
              }
            if (clean.isEmpty()) {
              emptyList<HentaiDatedRow>() to false
            } else {
              val items =
                clean.map { episode ->
                  AnimationItem(
                    source = StreamingSource.HENTAIPLAY,
                    rawId =
                      episode.url.trimEnd('/').substringAfterLast('/'),
                    title = episode.title,
                    pageUrl = episode.url,
                    posterUrl = episode.thumbUrl,
                    views = episode.views,
                    publishedAtUnix = episode.publishedAtUnix,
                    episodeNumber = episode.episodeNumber,
                  )
                }
              registerHentaiWpItemPairs(items, saveDisk = false)
                .mapIndexed { rank, (item, anime) ->
                  datedRowOf(item, anime, WP_HENTAI_SOURCES.size + 1, rank)
                } to true
            }
          }
        jobs.awaitAll()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  val rows = perSource.flatMap { it.first }
  // One disk save for the whole pool, not one per source.
  if (rows.isNotEmpty()) saveFallbackRegistry()
  val complete =
    perSource.size == WP_HENTAI_SOURCES.size + 1 &&
      perSource.all { it.second }
  val pool =
    HentaiNewestPool(rows = rows, fromCache = false, complete = complete)
  DiagLogger.log(
    "FEED",
    "hentai newest pool n=${rows.size} " +
      "dated=${rows.count { it.publishedAtUnix != null }} " +
      "views=${rows.count { it.views > 0L }} complete=$complete",
  )
  if (rows.isNotEmpty()) {
    synchronized(hentaiNewestPoolLock) {
      hentaiNewestPoolCache = pool
      hentaiNewestPoolCachedAtMs = System.currentTimeMillis()
      hentaiNewestPoolTtlMs =
        if (complete) NEWEST_POOL_TTL_MS
        else NEWEST_POOL_INCOMPLETE_TTL_MS
    }
  }
  return pool
}

/**
 * True when [candidate] is the same release slot as a kept
 * row: same series stem and either side is the series row
 * itself, or both are the same episode number. Different
 * episodes of one series are different releases and both
 * may stay; a sequel stem differs and never collapses.
 */
private fun hentaiRowConflicts(
  kept: List<HentaiDatedRow>,
  candidate: HentaiDatedRow,
): Boolean =
  candidate.stemKey.isNotBlank() && kept.any { other ->
    other.stemKey == candidate.stemKey &&
      (other.episodeNumber == null ||
        candidate.episodeNumber == null ||
        other.episodeNumber == candidate.episodeNumber)
  }

/**
 * Dedupe whole rows in the given (already sorted) order —
 * the first, best-ranked copy of a release stays exactly as
 * its own source served it; nothing is borrowed from the
 * dropped copy. Then, for a capped row, at most two cards
 * per series in the first pass, backfilled in order so the
 * row never shrinks below the available results.
 */
private fun selectHentaiRows(
  sorted: List<HentaiDatedRow>,
  limit: Int?,
): List<Anime> {
  val kept = ArrayList<HentaiDatedRow>()
  val seenIds = HashSet<Int>()
  for (row in sorted) {
    if (!seenIds.add(row.anime.id)) continue
    if (hentaiRowConflicts(kept, row)) continue
    kept.add(row)
  }
  if (limit == null) return kept.map { it.anime }
  val picked = ArrayList<HentaiDatedRow>()
  val perStem = HashMap<String, Int>()
  for (row in kept) {
    if (picked.size >= limit) break
    val count = perStem[row.stemKey] ?: 0
    if (row.stemKey.isNotBlank() && count >= 2) continue
    perStem[row.stemKey] = count + 1
    picked.add(row)
  }
  if (picked.size < limit) {
    val pickedIds = picked.map { it.anime.id }.toSet()
    for (row in kept) {
      if (picked.size >= limit) break
      if (row.anime.id !in pickedIds) picked.add(row)
    }
  }
  return picked.map { it.anime }
}

/**
 * Newest = real publish date desc across every source.
 * Rows whose card printed no date sort after every dated
 * row, interleaved by their own listing rank (each source
 * lists newest-first), never block-concatenated by source
 * and never assigned an invented date.
 */
internal fun mergeHentaiNewest(
  hanimeRows: List<HentaiDatedRow>,
  pool: HentaiNewestPool,
  limit: Int?,
): List<Anime> {
  val sorted =
    (hanimeRows + pool.rows).sortedWith(
      compareByDescending<HentaiDatedRow> {
        it.publishedAtUnix ?: Long.MIN_VALUE
      }.thenBy { it.rank }
        .thenBy { it.sourceOrder },
    )
  return selectHentaiRows(sorted, limit)
}

/**
 * Fallback trending = real card views desc, only rows that
 * printed views. No views anywhere means an empty row,
 * honestly — never the newest list relabelled popular.
 */
private fun hentaiPoolTrending(
  pool: HentaiNewestPool,
  limit: Int?,
): List<Anime> {
  val sorted =
    pool.rows.filter { it.views > 0L }.sortedWith(
      compareByDescending<HentaiDatedRow> { it.views }
        .thenByDescending { it.publishedAtUnix ?: Long.MIN_VALUE }
        .thenBy { it.rank }
        .thenBy { it.sourceOrder },
    )
  return selectHentaiRows(sorted, limit)
}

/** Home/see-all feeds from the pool alone, or null. */
internal fun hentaiPoolFeeds(
  pool: HentaiNewestPool,
  limit: Int?,
): AdultFeeds? {
  if (pool.rows.isEmpty()) return null
  return AdultFeeds(
    trending = hentaiPoolTrending(pool, limit),
    newest = mergeHentaiNewest(emptyList(), pool, limit),
  )
}

/** Home/see-all feeds from the WordPress sources, or null. */
internal suspend fun AdultResolver.wpFallbackFeeds(
  limit: Int?,
): AdultFeeds? = hentaiPoolFeeds(hentaiNewestPool(false), limit)

/**
 * Blank/genre search outcome from the WordPress sources,
 * or null when they cannot honestly serve it (a brand
 * filter, or a typed query with no genre — the typed
 * six-source search owns that branch). Genre counts are
 * counted from the rows actually shown.
 */
internal suspend fun AdultResolver.wpCatalogFallback(
  query: String,
  genres: Set<String>,
  brands: Set<String>,
  studios: Set<String>,
): AdultSearchOutcome? {
  if (brands.isNotEmpty()) return null
  if (query.isNotBlank() && genres.isEmpty()) return null
  var rows = wpFallbackRows(genres, pages = 2)
  if (query.isNotBlank()) {
    val tokens =
      TitleNormalizer.normalizeSearchText(query)
        .split(' ')
        .filter { it.length >= 2 }
    if (tokens.isNotEmpty()) {
      rows =
        rows.filter { row ->
          val haystack =
            TitleNormalizer.normalizeSearchText(row.displayTitle)
          tokens.all { it in haystack }
        }
    }
  }
  val studioRows = oppaiStudioRows(studios, query, genres)
  if (rows.isEmpty() && studioRows.isEmpty()) return null
  val counts =
    rows.flatMap { it.genres }
      .filter { it.isNotBlank() }
      .groupingBy { it }
      .eachCount()
      .entries
      .sortedWith(
        compareByDescending<Map.Entry<String, Int>> { it.value }
          .thenBy { it.key },
      )
      .map { AdultGenreCount(tag = it.key, count = it.value) }
  return AdultSearchOutcome(
    results = rows + studioRows,
    genreCounts = counts,
    brandCounts = emptyList(),
  )
}

// ------------------------------------------------------------------
// Animation playback: after the card's own source fails,
// the same title is searched on the other animation
// sources. The search itself is the filtered,
// animation-proven list path; the candidate must also
// prove title identity, and a series candidate must
// prove the episode exists. The returned active source
// is the source that really served the link, so the
// player's next-source step stays truthful.
// ------------------------------------------------------------------

internal suspend fun AnimationApiClient.resolveCrossSource(
  item: AnimationItem,
  episodeNumber: Int,
  excludedSources: Set<StreamingSource>,
): NetworkResult<ResolvedStreamsResult>? {
  if (AnimationBlacklist.isBlockedText(item.title) ||
    AnimationBlacklist.isBlockedTags(item.tags)
  ) {
    return null
  }
  val searchTitle = TitleNormalizer.stripTrailingNumber(item.title)
  if (searchTitle.isBlank()) return null
  val page =
    try {
      withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
        search(searchTitle, emptyList(), page = 1)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    } ?: return null
  val candidates =
    when (page) {
      is NetworkResult.Success -> page.data.items
      is NetworkResult.Error -> return null
    }
  val proven =
    candidates
      .filter { candidate ->
        candidate.source != item.source &&
          candidate.source !in excludedSources &&
          candidate.pageUrl != item.pageUrl &&
          !AnimationBlacklist.isBlockedText(candidate.title) &&
          !AnimationBlacklist.isBlockedTags(candidate.tags) &&
          TitleNormalizer.isDuplicate(searchTitle, candidate.title)
      }
      .distinctBy { it.pageUrl }
      .sortedByDescending {
        TitleNormalizer.score(searchTitle, it.title)
      }
      .take(3)
  val attempted = ArrayList<StreamingSource>()
  for (candidate in proven) {
    // Episode proof: a single-video candidate serves
    // episode 1 only; a series candidate must list the
    // requested episode. Anything else is skipped, never
    // substituted with a different episode.
    var episodePageUrl: String? = null
    if (episodeNumber > 1) {
      val details =
        try {
          withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
            fetchDetails(candidate)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      val urls =
        (details as? NetworkResult.Success)
          ?.data?.episodePageUrls.orEmpty()
      episodePageUrl = urls.getOrNull(episodeNumber - 1)
      if (episodePageUrl == null) continue
    } else if (candidate.episodeNumber != 1) {
      continue
    }
    attempted.add(candidate.source)
    val result =
      try {
        withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
          resolveStreams(candidate, episodeNumber, episodePageUrl)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    if (result is NetworkResult.Success && result.data.isNotEmpty()) {
      return NetworkResult.Success(
        ResolvedStreamsResult(
          links = result.data,
          activeSource = result.data.first().source,
          attemptedSources = attempted.toList(),
        ),
      )
    }
  }
  return null
}

// ------------------------------------------------------------------
// Hentai details without the catalog / series episodes.
// ------------------------------------------------------------------

/**
 * fix228: a WordPress series card (home/genre fallback)
 * carries only its series page; its real episode list
 * is fetched here, once, and kept in the registry.
 * Episode-level rows and any failure keep the entry
 * exactly as it was.
 */
internal suspend fun AdultResolver.enrichSeriesEpisodes(
entry: HentaiFallbackEntry,
forceRefresh: Boolean = false,
): HentaiFallbackEntry {
  // fix232: manual refresh re-asks the own source even
  // when episodes are already known, and unions by number.
  if (!forceRefresh && entry.episodePageUrls.isNotEmpty()) return entry
  val episodes =
    try {
      withTimeoutOrNull(CROSS_SOURCE_TIMEOUT_MS) {
        when {
          entry.source == StreamingSource.WATCHHENTAI &&
            "/series/" in entry.pageUrl ->
            when (val r = watchHentaiClient.fetchSeriesEpisodes(entry.pageUrl)) {
              is NetworkResult.Success ->
                r.data.map { it.number to it.url }
              is NetworkResult.Error -> emptyList()
            }
          entry.source == StreamingSource.HENTAIMAMA &&
            "/tvshows/" in entry.pageUrl ->
            when (val r = hentaiMamaClient?.fetchSeriesEpisodes(entry.pageUrl)) {
              is NetworkResult.Success ->
                r.data.map { it.number to it.url }
              else -> emptyList()
            }
          else -> emptyList()
        }
      } ?: emptyList()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  if (episodes.isEmpty()) return entry
  val sorted = episodes.sortedBy { it.first }
  // fix232: union with the known list by episode number
  // (known URL wins its number; numbering stays aligned
  // with blank padding, the registry's index+1 rule).
  val freshByNumber = sorted.toMap()
  val maxNumber = maxOf(
    entry.episodePageUrls.size,
    freshByNumber.keys.maxOrNull() ?: 0,
  )
  val unionUrls = (1..maxNumber).map { number ->
    entry.episodePageUrls.getOrNull(number - 1)
      ?.takeIf { it.isNotBlank() }
      ?: freshByNumber[number].orEmpty()
  }
  val unionTitles = (1..maxNumber).map { number ->
    entry.episodeTitles.getOrNull(number - 1).orEmpty()
  }
  if (unionUrls == entry.episodePageUrls) return entry
  val enriched =
    entry.copy(
      episodePageUrls = unionUrls,
      episodeTitles = unionTitles,
    )
  val effective = registerFallbackEntry(enriched)
  saveFallbackRegistry()
  return effective
}

/**
 * fix228: details for a catalog title when the catalog
 * itself is unreachable but the title is already known
 * (library/history row). The known card opens; its
 * episode list comes from the proven fallback rows for
 * that title, or episode 1 alone when none answered —
 * playback still re-proves title + episode in the
 * chain. Null only when the title itself is unknown.
 */
suspend fun AdultResolver.fetchDetailsWithoutCatalog(
  animeId: Int,
  knownTitle: String,
): NetworkResult<Anime>? {
  if (knownTitle.isBlank()) return null
  return try {
    val rows =
      searchFallbackRows(knownTitle, emptyList()).filter { row ->
        TitleNormalizer.isDuplicate(
          TitleNormalizer.stripTrailingNumber(knownTitle),
          TitleNormalizer.stripTrailingNumber(row.displayTitle),
        )
      }
    val numbers =
      rows.mapNotNull { it.episodes.firstOrNull()?.episodeNumber }
        .distinct()
        .sorted()
        .ifEmpty { listOf(1) }
    val poster =
      rows.firstNotNullOfOrNull { it.coverImageUrl }
    val base = rows.firstOrNull()
    val card =
      base?.copy(
        id = animeId,
        displayTitle = knownTitle,
        romajiTitle = knownTitle,
        synonyms = listOf(knownTitle),
        coverImageUrl = poster,
        genres = emptyList(),
        episodes =
          numbers.map { number ->
            Episode(
              animeId = animeId,
              episodeNumber = number,
              title = "",
              thumbnailUrl = poster,
            )
          },
        episodesCount = numbers.size,
      )
        ?: Anime(
          id = animeId,
          romajiTitle = knownTitle,
          displayTitle = knownTitle,
          synonyms = listOf(knownTitle),
          description = null,
          episodesCount = 1,
          durationMinutes = null,
          popularity = 0,
          genres = emptyList(),
          countryOfOrigin = null,
          coverImageUrl = null,
          episodes =
            listOf(
              Episode(
                animeId = animeId,
                episodeNumber = 1,
                title = "",
              ),
            ),
        )
    // fix230: fill whatever the fallback rows could not
    // (poster/description/genres/episodes) from the next
    // WordPress source, sequentially, proven title only.
    NetworkResult.Success(mergeWpIntoHentaiAnime(card))
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}


// ------------------------------------------------------------------
// fix230: sequential poster heal + sequential details merge.
// One source at a time, in section order, stopping at the
// first identity-proven same-title candidate that actually
// fills the missing piece. Only failure/empty branches run
// this — a complete card makes no extra request. Identity
// proof is the resolveCrossSource rule (isDuplicate on the
// episode-stripped title, best score first); candidate
// title AND tags are blacklist-checked before any use, and
// merged tags are cleaned + re-checked, so the forbidden
// filter is never weakened. The original id, title, source
// and page URL always stay; only empty fields are filled.
// ------------------------------------------------------------------

private const val HEAL_TOTAL_TIMEOUT_MS = 60_000L
private const val HEAL_MAX_SOURCES = 17

/** Animation sources in merged-search order (rulevid stays out). */
private val ANIMATION_HEAL_SOURCES =
  listOf(
    StreamingSource.RULE34VIDEO,
    StreamingSource.PORN3DX,
    StreamingSource.RULE34TUBE,
    StreamingSource.XVIDEOS,
    StreamingSource.XHAMSTER,
    StreamingSource.EPORNER,
    StreamingSource.HENTAIGASM,
    StreamingSource.WATCHHENTAI,
    StreamingSource.HENTAIMAMA,
    StreamingSource.PORNHUB,
    StreamingSource.REDTUBE,
    StreamingSource.PORNTREX,
    StreamingSource.XNXX,
    StreamingSource.YOUJIZZ,
    StreamingSource.TUBE8,
    StreamingSource.FREEPORNVIDEOS,
    StreamingSource.THUMBZILLA,
  )

/**
 * Poster URL validation, same rules as
 * SexVideoApiClient.validThumbUrl (the film path uses that
 * one directly; hentai/animation have no instance of it):
 * absolute http(s) only, protocol-relative normalized, no
 * double slash in the path, no unsigned /plain/ thumb, no
 * bare video file, no raw THUMBNUM template or
 * lightbox-blank placeholder.
 */
internal fun validAdultPosterUrl(raw: String?): String? {
  val url = raw?.trim().takeIf { !it.isNullOrBlank() } ?: return null
  val absolute =
    when {
      url.startsWith("https://") || url.startsWith("http://") -> url
      url.startsWith("//") -> "https:$url"
      else -> return null
    }
  val path = absolute.substringBefore('?').substringBefore('#')
  if ("//" in path.substringAfter("://")) return null
  if ("/plain/" in path) {
    val query = absolute.substringAfter('?', "")
    if ("hash=" !in query && "hdnea=" !in query) return null
  }
  val lower = path.lowercase()
  if (lower.endsWith(".mov") || lower.endsWith(".mp4")) return null
  if ("THUMBNUM" in path || "lightbox-blank" in lower) return null
  return absolute
}

/** Own source last: the next source is tried first. */
private fun <T> ownSourceLast(sources: List<T>, own: T?): List<T> =
  if (own == null || own !in sources) sources
  else sources.filter { it != own } + own

/**
 * Identity-proven candidates for [title], best score first:
 * blacklist-clean title/tags and isDuplicate against the
 * episode-stripped title — the resolveCrossSource proof.
 */
private fun provenCandidates(
  title: String,
  candidates: List<AnimationItem>,
  excludePageUrl: String?,
): List<AnimationItem> {
  val searchTitle = TitleNormalizer.stripTrailingNumber(title)
  if (searchTitle.isBlank()) return emptyList()
  return candidates
    .filter { candidate ->
      candidate.pageUrl.isNotBlank() &&
        candidate.pageUrl != excludePageUrl &&
        !AnimationBlacklist.isBlockedText(candidate.title) &&
        !AnimationBlacklist.isBlockedTags(candidate.tags) &&
        TitleNormalizer.isDuplicate(searchTitle, candidate.title)
    }
    .distinctBy { it.pageUrl }
    // fix236: score first; completeness/freshness tiebreak.
    .sortedWith(
      compareByDescending<AnimationItem> {
        TitleNormalizer.score(searchTitle, it.title)
      }.thenByDescending { it.episodeNumber }
        .thenByDescending { it.publishedAtUnix ?: Long.MIN_VALUE },
    )
    .take(3)
}

private fun healDeadlineMs(): Long =
  System.currentTimeMillis() + HEAL_TOTAL_TIMEOUT_MS

/** Milliseconds left for one source, capped per source. */
private fun healBudgetMs(deadlineMs: Long): Long =
  minOf(CROSS_SOURCE_TIMEOUT_MS, deadlineMs - System.currentTimeMillis())

/**
 * fix230 poster heal behind AdultResolver.healPoster.
 * Hentai: Hanime catalog first (only for a fallback-row
 * card — a Hanime card's own poster is the one that just
 * failed), then the three WordPress sources in order, own
 * source last. Animation: the animation sources in merged
 * order, own source last. Film: the sequential borrowPoster
 * path. First proven valid poster wins and is stored in
 * the registry under the ORIGINAL domain id.
 */
internal suspend fun AdultResolver.healPosterSequential(
  domainId: Int,
  title: String,
): String? {
  val cleanTitle = title.trim()
  if (cleanTitle.isBlank() ||
    AnimationBlacklist.isBlockedText(cleanTitle)
  ) {
    return null
  }
  return try {
    if (SourceIds.isSexVideoId(domainId)) {
      return sexVideoResolver?.borrowPoster(domainId, force = true)
    }
    val entry = fallbackEntryFor(domainId)
    if (entry != null &&
      (AnimationBlacklist.isBlockedText(entry.displayTitle) ||
        AnimationBlacklist.isBlockedTags(entry.tags))
    ) {
      return null
    }
    val client = animationClient ?: return null
    val deadlineMs = healDeadlineMs()
    if (SourceIds.isAnimationId(domainId)) {
      val sources =
        ownSourceLast(ANIMATION_HEAL_SOURCES, entry?.source)
          .take(HEAL_MAX_SOURCES)
      for (source in sources) {
        val budget = healBudgetMs(deadlineMs)
        if (budget <= 0L) break
        val candidates =
          withTimeoutOrNull(budget) {
            client.searchOneAnimationSource(source, cleanTitle)
          } ?: continue
        for (candidate in provenCandidates(
          cleanTitle, candidates, entry?.pageUrl,
        )) {
          val poster = validAdultPosterUrl(candidate.posterUrl)
            ?: continue
          return storeHealedPoster(domainId, cleanTitle, poster)
        }
      }
      return null
    }
    // Hentai (Hanime catalog card or fallback row).
    if (SourceIds.isHentaiFallbackId(domainId)) {
      val budget = healBudgetMs(deadlineMs)
      if (budget > 0L) {
        val poster =
          withTimeoutOrNull(budget) {
            hanimeCatalogPoster(cleanTitle)
          }?.let { validAdultPosterUrl(it) }
        if (poster != null) {
          return storeHealedPoster(domainId, cleanTitle, poster)
        }
      }
    }
    for (source in ownSourceLast(WP_HENTAI_SOURCES, entry?.source)) {
      val budget = healBudgetMs(deadlineMs)
      if (budget <= 0L) break
      val candidates =
        withTimeoutOrNull(budget) {
          client.searchOneHentaiWpSource(source, cleanTitle)
        } ?: continue
      for (candidate in provenCandidates(
        cleanTitle, candidates, entry?.pageUrl,
      )) {
        val poster = validAdultPosterUrl(candidate.posterUrl)
          ?: continue
        return storeHealedPoster(domainId, cleanTitle, poster)
      }
    }
    null
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

// Episode urls merge opportunistically during a merge
// triggered by a missing poster/description/tags; a
// single-episode entry alone never triggers a search, so
// the healthy details path stays as fast as before.
private fun HentaiFallbackEntry.detailsIncomplete(): Boolean =
  posterUrl.isNullOrBlank() ||
    description.isNullOrBlank() ||
    tags.isEmpty()

/**
 * Fill ONLY the empty fields of [entry] from a proven
 * candidate's details. Id/title/source/pageUrl never move;
 * merged tags are blacklist-cleaned, and a candidate whose
 * detail title/tags are blocked contributes nothing.
 */
private fun mergeEntryFields(
  entry: HentaiFallbackEntry,
  details: AnimationDetails,
  forceRefresh: Boolean = false,
  // fix236: a proven candidate that is more complete or
  // fresher wins poster/description; id/title/source/pageUrl
  // still never move.
  candidateWins: Boolean = false,
): HentaiFallbackEntry {
  val item = details.item
  if (AnimationBlacklist.isBlockedText(item.title) ||
    AnimationBlacklist.isBlockedTags(item.tags)
  ) {
    return entry
  }
  val mergedTags =
    if (forceRefresh) {
      // fix232: forced refresh unions the tags (cleaned +
      // re-checked below), never replaces them wholesale.
      AnimationBlacklist.cleanTags(entry.tags + item.tags)
    } else if (entry.tags.isEmpty()) {
      AnimationBlacklist.cleanTags(item.tags)
    } else {
      entry.tags
    }
  if (AnimationBlacklist.isBlockedTags(mergedTags)) return entry
  // fix232: episode UNION by position (known URL wins its
  // number, a longer proven list extends it) instead of
  // fill-only-when-empty, so a source ahead on episodes
  // actually adds its rows.
  val maxEpisodes = maxOf(
    entry.episodePageUrls.size,
    details.episodePageUrls.size,
  )
  val unionUrls = (0 until maxEpisodes).map { index ->
    entry.episodePageUrls.getOrNull(index)
      ?.takeIf { it.isNotBlank() }
      ?: details.episodePageUrls.getOrNull(index).orEmpty()
  }
  val unionTitles = (0 until maxEpisodes).map { index ->
    entry.episodeTitles.getOrNull(index)
      ?.takeIf { it.isNotBlank() }
      ?: details.episodeTitles.getOrNull(index).orEmpty()
  }
  return entry.copy(
    posterUrl =
      if (forceRefresh || candidateWins) {
        validAdultPosterUrl(item.posterUrl)
          ?: entry.posterUrl?.takeIf { it.isNotBlank() }
      } else {
        entry.posterUrl?.takeIf { it.isNotBlank() }
          ?: validAdultPosterUrl(item.posterUrl)
      },
    description =
      if (forceRefresh || candidateWins) {
        item.description?.takeIf { it.isNotBlank() }
          ?: entry.description?.takeIf { it.isNotBlank() }
      } else {
        entry.description?.takeIf { it.isNotBlank() }
          ?: item.description?.takeIf { it.isNotBlank() }
      },
    tags = mergedTags,
    durationSeconds =
      if (forceRefresh) {
        item.durationSeconds ?: entry.durationSeconds
      } else {
        entry.durationSeconds ?: item.durationSeconds
      },
    views = maxOf(entry.views, item.views),
    // fix236: freshest sane date wins, never first/last.
    publishedAtUnix =
      listOfNotNull(entry.publishedAtUnix, item.publishedAtUnix)
        .filter {
          it > 0L &&
            it <= System.currentTimeMillis() / 1000L + 86_400L
        }
        .maxOrNull(),
    episodePageUrls = unionUrls,
    episodeTitles = unionTitles,
    detailsEnriched = true,
  )
}


/** fix236: hentai details sources in playback-chain order. */
private val HENTAI_DETAILS_SOURCES =
  listOf(
    StreamingSource.WATCHHENTAI,
    StreamingSource.HENTAIMAMA,
    StreamingSource.HSTREAM,
    StreamingSource.HENTAIGASM,
    StreamingSource.HENTAIPLAY,
    StreamingSource.OPPAISTREAM,
  )

private data class EpisodeRow(
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String?,
  val views: Long = 0L,
  val publishedAtUnix: Long? = null,
)

/**
 * fix236: HStream/HentaiPlay/Oppai have no series page, only
 * episode search. Their proven rows become the same
 * AnimationDetails shape the merge already consumes:
 * episode existence + poster only, no invented description
 * or tags, and playback links are never fetched here.
 * Identity is stricter than playback: the cleaned stem must
 * match exactly, so a sequel's episodes never join the
 * original (Bible Black vs New Testament).
 */
internal suspend fun AdultResolver.episodeOnlyHentaiDetails(
  source: StreamingSource,
  title: String,
): AnimationDetails? {
  val query = TitleNormalizer.stripTrailingNumber(title)
  if (query.isBlank()) return null
  val rows: List<EpisodeRow> =
    when (source) {
      StreamingSource.HSTREAM ->
        (hStreamClient?.searchVideos(query)
          as? NetworkResult.Success)?.data?.map {
          EpisodeRow(it.title, it.url, it.episodeNumber, it.thumbUrl)
        }
      StreamingSource.HENTAIPLAY ->
        (hentaiPlayClient?.searchEpisodes(query)
          as? NetworkResult.Success)?.data?.map {
          EpisodeRow(
            it.title, it.url, it.episodeNumber, it.thumbUrl,
            it.views, it.publishedAtUnix,
          )
        }
      StreamingSource.OPPAISTREAM ->
        (oppaiClient?.searchEpisodes(query)
          as? NetworkResult.Success)?.data?.map {
          EpisodeRow(it.title, it.url, it.episodeNumber, it.thumbUrl)
        }
      else -> null
    } ?: return null
  val stem =
    TitleNormalizer.normalizeSearchText(
      TitleNormalizer.stripTrailingNumber(title),
    )
  val proven =
    rows.filter { row ->
      row.url.isNotBlank() &&
        row.episodeNumber in 1..500 &&
        !AnimationBlacklist.isBlockedText(row.title) &&
        TitleNormalizer.normalizeSearchText(
          TitleNormalizer.stripTrailingNumber(row.title),
        ) == stem
    }.distinctBy { it.episodeNumber }
      .sortedBy { it.episodeNumber }
  if (proven.isEmpty()) return null
  val maxEpisode = proven.maxOf { it.episodeNumber }
  val urls = MutableList(maxEpisode) { "" }
  proven.forEach { urls[it.episodeNumber - 1] = it.url }
  DiagLogger.log(
    "REFRESH236",
    "episodeOnly source=$source proven=${proven.size} " +
      "maxEpisode=$maxEpisode",
  )
  return AnimationDetails(
    item = AnimationItem(
      source = source,
      rawId = "",
      title = proven.first().title,
      pageUrl = proven.first().url,
      posterUrl =
        proven.firstNotNullOfOrNull {
          validAdultPosterUrl(it.thumbUrl)
        },
      views = proven.maxOf { it.views },
      publishedAtUnix =
        proven.mapNotNull { it.publishedAtUnix }.maxOrNull(),
      episodeNumber = maxEpisode,
    ),
    episodePageUrls = urls,
  )
}

/**
 * Sequential cross-source details merge for a registry
 * entry (hentai WP sources or animation sources, own
 * source last). Stops as soon as the entry is complete or
 * the time budget ends; returns the registered merged
 * entry, or null when no source filled anything.
 */
internal suspend fun AdultResolver.crossMergeEntryDetails(
  entry: HentaiFallbackEntry,
  forceRefresh: Boolean = false,
): HentaiFallbackEntry? {
  // fix232: the manual «آپدیت» bypasses the incomplete-only
  // and once-per-session guards and walks every source,
  // unioning episodes even into a complete card. The
  // attempt is still marked, so the background path does
  // not repeat the walk right after.
  if (!forceRefresh && !entry.detailsIncomplete()) return null
  val firstAttempt = markCrossDetailsAttempted(entry.domainId)
  if (!forceRefresh && !firstAttempt) return null
  if (AnimationBlacklist.isBlockedText(entry.displayTitle) ||
    AnimationBlacklist.isBlockedTags(entry.tags)
  ) {
    return null
  }
  val client = animationClient ?: return null
  val deadlineMs = healDeadlineMs()
  var current = entry
  val sources =
    if (entry.isAnimation) {
      ownSourceLast(ANIMATION_HEAL_SOURCES, entry.source)
        .take(HEAL_MAX_SOURCES)
    } else {
      ownSourceLast(HENTAI_DETAILS_SOURCES, entry.source)
    }
  // fix236: animation entries whose metadata completed but
  // whose episode list is still single keep walking only
  // until both series sources (the only >1 episode lists)
  // were tried — never the whole 17 for episodes alone.
  val triedSeries = HashSet<StreamingSource>()
  fun needsMore(): Boolean =
    current.detailsIncomplete() ||
      (entry.isAnimation &&
        current.episodePageUrls.size <= 1 &&
        triedSeries.size < 2)
  for (source in sources) {
    if (!forceRefresh && !needsMore()) break
    if (source == StreamingSource.WATCHHENTAI ||
      source == StreamingSource.HENTAIMAMA
    ) {
      triedSeries.add(source)
    }
    val budget = healBudgetMs(deadlineMs)
    if (budget <= 0L) break
    if (!entry.isAnimation && source !in WP_HENTAI_SOURCES) {
      // fix236: episode-only source adapter (10 s cap).
      val data =
        withTimeoutOrNull(minOf(10_000L, budget)) {
          episodeOnlyHentaiDetails(source, entry.displayTitle)
        } ?: continue
      if (AnimationBlacklist.isBlockedText(data.item.title)) {
        continue
      }
      current = mergeEntryFields(
        current, data, forceRefresh,
        candidateWins =
          data.episodePageUrls.count { it.isNotBlank() } >
            current.episodePageUrls.count { it.isNotBlank() },
      )
      continue
    }
    val candidates =
      withTimeoutOrNull(budget) {
        if (entry.isAnimation) {
          client.searchOneAnimationSource(source, entry.displayTitle)
        } else {
          client.searchOneHentaiWpSource(source, entry.displayTitle)
        }
      } ?: continue
    for (candidate in provenCandidates(
      entry.displayTitle, candidates, entry.pageUrl,
    )) {
      if (!forceRefresh && !needsMore()) break
      val detailBudget = healBudgetMs(deadlineMs)
      if (detailBudget <= 0L) break
      val details =
        withTimeoutOrNull(detailBudget) {
          client.fetchDetails(candidate)
        }
      val data =
        (details as? NetworkResult.Success)?.data ?: continue
      // fix236: more episodes or a fresher date wins fields.
      val candidateWins =
        data.episodePageUrls.count { it.isNotBlank() } >
          current.episodePageUrls.count { it.isNotBlank() } ||
          (data.item.publishedAtUnix ?: 0L) >
            (current.publishedAtUnix ?: 0L)
      current =
        mergeEntryFields(current, data, forceRefresh, candidateWins)
    }
  }
  DiagLogger.log(
    "REFRESH232",
    "crossMerge id=${entry.domainId} animation=${entry.isAnimation} " +
      "force=$forceRefresh episodes=" +
      "${entry.episodePageUrls.size}->${current.episodePageUrls.size}",
  )
  if (current == entry) return null
  val effective = registerFallbackEntry(current)
  saveFallbackRegistry()
  return effective
}

/**
 * fix230 hentai-fallback details: own-source series
 * episodes first (existing), then the sequential WP merge
 * for whatever is still empty. A blocked entry stays an
 * error, never a card.
 */
internal suspend fun AdultResolver.hentaiEntryDetails(
  entry: HentaiFallbackEntry,
  forceRefresh: Boolean = false,
): NetworkResult<Anime> {
  if (AnimationBlacklist.isBlockedText(entry.displayTitle) ||
    AnimationBlacklist.isBlockedTags(entry.tags)
  ) {
    return NetworkResult.Error(NetworkFailure.NotFound())
  }
  var current = enrichSeriesEpisodes(entry, forceRefresh)
  if (forceRefresh || current.detailsIncomplete()) {
    crossMergeEntryDetails(current, forceRefresh)
      ?.let { current = it }
  }
  return NetworkResult.Success(fallbackEntryToAnime(current))
}

/**
 * fix230 Hanime-card details merge: a known Hanime title
 * whose card is missing poster/description/genres (episode list expands only
 * opportunistically during such a merge; or a
 * known-card rebuild when the catalog is down) fills ONLY
 * the empty fields from the next WordPress source with a
 * proven same-title candidate, sequentially. Complete
 * cards and blocked titles return untouched, no request.
 */
internal suspend fun AdultResolver.mergeWpIntoHentaiAnime(
  anime: Anime,
  forceRefresh: Boolean = false,
): Anime {
  // fix232: forced refresh merges episodes even into a
  // complete card and bypasses the once-per-session guard
  // (still marking the attempt for the background path).
  val complete =
    !anime.coverImageUrl.isNullOrBlank() &&
      !anime.description.isNullOrBlank() &&
      anime.genres.isNotEmpty()
  if (!forceRefresh && complete) return anime
  if (AnimationBlacklist.isBlockedText(anime.displayTitle) ||
    AnimationBlacklist.isBlockedTags(anime.genres)
  ) {
    return anime
  }
  val firstAttempt = markCrossDetailsAttempted(anime.id)
  if (!forceRefresh && !firstAttempt) return anime
  val client = animationClient ?: return anime
  val deadlineMs = healDeadlineMs()
  var current = anime
  for (source in HENTAI_DETAILS_SOURCES) {
    val stillIncomplete =
      current.coverImageUrl.isNullOrBlank() ||
        current.description.isNullOrBlank() ||
        current.genres.isEmpty()
    if (!forceRefresh && !stillIncomplete) break
    val budget = healBudgetMs(deadlineMs)
    if (budget <= 0L) break
    // fix236: WP sources search+details; the three
    // episode-only sources go through the adapter. Both
    // yield the same AnimationDetails shape.
    val provenDetails: List<AnimationDetails> =
      if (source in WP_HENTAI_SOURCES) {
        val candidates =
          withTimeoutOrNull(budget) {
            client.searchOneHentaiWpSource(source, anime.displayTitle)
          } ?: continue
        val out = ArrayList<AnimationDetails>()
        for (candidate in provenCandidates(
          anime.displayTitle, candidates, null,
        )) {
          val detailBudget = healBudgetMs(deadlineMs)
          if (detailBudget <= 0L) break
          val details =
            withTimeoutOrNull(detailBudget) {
              client.fetchDetails(candidate)
            }
          (details as? NetworkResult.Success)?.data?.let {
            out.add(it)
          }
          // First proven candidate only, as before: no
          // extra details requests on this path.
          if (out.isNotEmpty()) break
        }
        out
      } else {
        listOfNotNull(
          withTimeoutOrNull(minOf(10_000L, budget)) {
            episodeOnlyHentaiDetails(source, anime.displayTitle)
          },
        )
      }
    for (data in provenDetails) {
      val item = data.item
      if (AnimationBlacklist.isBlockedText(item.title) ||
        AnimationBlacklist.isBlockedTags(item.tags)
      ) {
        continue
      }
      val mergedGenres =
        if (forceRefresh) {
          AnimationBlacklist.cleanTags(current.genres + item.tags)
        } else if (current.genres.isEmpty()) {
          AnimationBlacklist.cleanTags(item.tags)
        } else {
          current.genres
        }
      if (AnimationBlacklist.isBlockedTags(mergedGenres)) continue
      val cover =
        if (forceRefresh) {
          validAdultPosterUrl(item.posterUrl)
            ?: current.coverImageUrl?.takeIf { it.isNotBlank() }
        } else {
          current.coverImageUrl?.takeIf { it.isNotBlank() }
            ?: validAdultPosterUrl(item.posterUrl)
        }
      // fix232: episode UNION by number (known row wins),
      // not only when the card had a single episode.
      val episodesByNumber =
        LinkedHashMap<Int, Episode>()
      current.episodes.forEach { episode ->
        episodesByNumber.putIfAbsent(
          episode.episodeNumber, episode,
        )
      }
      data.episodePageUrls.forEachIndexed { index, url ->
        // fix236: gap padding is not an episode.
        if (url.isBlank()) return@forEachIndexed
        val number = index + 1
        episodesByNumber.putIfAbsent(
          number,
          Episode(
            animeId = current.id,
            episodeNumber = number,
            title = data.episodeTitles.getOrNull(index).orEmpty(),
            thumbnailUrl = cover,
          ),
        )
      }
      val episodes =
        episodesByNumber.values.sortedBy { it.episodeNumber }
      current =
        current.copy(
          coverImageUrl = cover,
          description =
            if (forceRefresh) {
              item.description?.takeIf { it.isNotBlank() }
                ?: current.description?.takeIf { it.isNotBlank() }
            } else {
              current.description?.takeIf { it.isNotBlank() }
                ?: item.description?.takeIf { it.isNotBlank() }
            },
          genres = mergedGenres,
          episodes = episodes,
          episodesCount = episodes.size,
          // fix236: freshest sane date wins.
          publishedAtUnix =
            listOfNotNull(current.publishedAtUnix, item.publishedAtUnix)
              .filter {
                it > 0L &&
                  it <= System.currentTimeMillis() / 1000L + 86_400L
              }
              .maxOrNull(),
        )
      // A filled poster is stored under the original id so
      // home/search registry patching shows it on return.
      if (!cover.isNullOrBlank() &&
        (anime.coverImageUrl.isNullOrBlank() || forceRefresh)
      ) {
        storeHealedPoster(current.id, current.displayTitle, cover)
      }
      break
    }
  }
  return current
}

// ------------------------------------------------------------------
// fix232: Hanime grouping + catalog access, moved from
// AdultResolver (push payload cap). Same rules as before;
// forceRefresh reads the catalog manually (fetchCatalogManual)
// instead of the cached/SWR copy.
// ------------------------------------------------------------------

/**
 * The whole Hanime catalog: cached/SWR normally, a manual
 * fresh fetch when [forceRefresh]. Null when unreadable.
 */
internal suspend fun AdultResolver.catalogItems(
  forceRefresh: Boolean = false,
): List<HanimeItem>? {
  return try {
    val result =
      if (forceRefresh) hanime.fetchCatalogManual()
      else hanime.fetchCatalog()
    when (result) {
      is NetworkResult.Success -> result.data
      is NetworkResult.Error -> null
    }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

/**
 * The grouped [Anime] for [item], or null when the item is
 * alone in its group (or the catalog cannot be read — the
 * caller falls back to the single-episode card). Group key
 * = cleaned base title + series slug stem: two catalog
 * items merge ONLY when both agree, so a different series
 * never joins the episode list. Number collisions keep the
 * opened item, then the most-viewed.
 */
internal suspend fun AdultResolver.groupedAnimeFor(
  item: HanimeItem,
  forceRefresh: Boolean = false,
): Anime? {
  val items = catalogItems(forceRefresh) ?: return null
  val key = adultGroupKey(item)
  val group = items.filter { adultGroupKey(it) == key }
  if (group.size < 2) return null
  val domainId = SourceIds.hanimeDomainId(item.id)
  val episodes =
    group
      .sortedWith(
        compareBy<HanimeItem> { parseEpisodeNumber(it.slug) }
          .thenByDescending { if (it.id == item.id) 1 else 0 }
          .thenByDescending { it.views },
      )
      .distinctBy { parseEpisodeNumber(it.slug) }
      .map { grouped ->
        Episode(
          animeId = domainId,
          episodeNumber = parseEpisodeNumber(grouped.slug),
          title = "",
        )
      }
  if (episodes.size < 2) return null
  val cleanTitle = TitleCleaner.cleanTitleForDisplay(item.name)
  val base = item.toAnime()
  return base.copy(
    displayTitle = cleanTitle.ifBlank { item.name },
    romajiTitle = cleanTitle.ifBlank { item.name },
    synonyms =
      group.map { it.name }.filter { it.isNotBlank() }.distinct(),
    episodes = episodes,
    episodesCount = episodes.size,
  )
}

/** Grouping key: cleaned base title + series slug stem. */
private fun adultGroupKey(item: HanimeItem): String {
  val base =
    TitleNormalizer.normalizeSearchText(
      TitleCleaner.cleanTitleForDisplay(item.name),
    )
  return base + "|" + seriesSlugStem(item.slug)
}

/** Slug minus a trailing episode number; itself when none. */
private fun seriesSlugStem(slug: String): String {
  val trimmed = slug.trim()
  val dash = trimmed.lastIndexOf('-')
  if (dash > 0) {
    val tail = trimmed.substring(dash + 1)
    if (tail.isNotEmpty() && tail.all { it.isDigit() }) {
      return trimmed.substring(0, dash).ifBlank { trimmed }
    }
  }
  return trimmed
}

/**
 * The catalog item for one episode of a grouped title:
 * same group key as [baseItem] and the requested episode
 * number. Null when the catalog cannot be read or no such
 * item exists — the caller falls back to the base item.
 */
internal suspend fun AdultResolver.itemForGroupedEpisode(
  baseItem: HanimeItem,
  episodeNumber: Int,
): HanimeItem? {
  val items = catalogItems() ?: return null
  val key = adultGroupKey(baseItem)
  return items
    .filter {
      adultGroupKey(it) == key &&
        parseEpisodeNumber(it.slug) == episodeNumber
    }
    .maxByOrNull { it.views }
}

// ------------------------------------------------------------------
// fix252: title rescue for adult details + animation playback
// section guard. A card whose id/registry/catalog path failed
// (Hanime catalog asleep at tap time, fallback/animation
// registry entry evicted or crossed, sex-video registry and
// last-seen both gone) used to stay a bare title+poster seed,
// and the manual «آپدیت» repeated the same dead path. The
// rescue searches ONLY the card's own section sources by the
// known title, takes the most complete identity-proven
// same-title version (isDuplicate proof + blacklist checks,
// exactly like the heal/merge walks above), and registers it
// under the requested id so details/playback heal for good.
// No proven candidate means null — the caller keeps its
// honest error; a different title is never substituted and
// no source name reaches the UI.
// ------------------------------------------------------------------

/** Completeness rank for one proven candidate's details. */
private fun AnimationDetails.completenessScore(): Int {
  var score = 0
  if (!validAdultPosterUrl(item.posterUrl).isNullOrBlank()) score += 4
  if (!item.description.isNullOrBlank()) score += 4
  if (item.tags.isNotEmpty()) score += 2
  if (item.durationSeconds != null) score += 1
  if (item.publishedAtUnix != null) score += 1
  score += episodePageUrls.count { it.isNotBlank() }.coerceAtMost(6)
  return score
}

/** True when a proven candidate needs no further source. */
private fun AnimationDetails.isCompleteForRescue(): Boolean =
  !validAdultPosterUrl(item.posterUrl).isNullOrBlank() &&
    !item.description.isNullOrBlank() &&
    item.tags.isNotEmpty()

/**
 * Animation title rescue: sequential walk of the animation
 * sources (merged order), proven candidates only, most
 * complete version wins; the walk stops at the first
 * complete version or when the 60 s budget ends. The
 * winning candidate's real source/page identity registers
 * under [domainId] (a stable-id redirect to an existing
 * same-page entry still returns the card under [domainId],
 * and playback title-rescues that id — see
 * [resolveAnimationStreamsByTitle]).
 */
private suspend fun AdultResolver.rescueAnimationByTitle(
  domainId: Int,
  knownTitle: String,
  knownPosterUrl: String?,
): NetworkResult<Anime>? {
  val client = animationClient ?: return null
  // fix254: exact-title search only used to miss uploads
  // whose source title differs slightly; a second pass with
  // a shortened core query finds them, while identity proof
  // and the blacklist still judge against the FULL known
  // title — nothing is weakened.
  val coreQuery =
    knownTitle.trim().split(Regex("\\s+"))
      .filter { it.isNotBlank() }
      .take(3)
      .joinToString(" ")
      .takeIf { it.isNotBlank() && it != knownTitle.trim() }
  val queries = listOfNotNull(knownTitle, coreQuery)
  var best: AnimationDetails? = null
  for (query in queries) {
  val deadlineMs = healDeadlineMs()
  for (source in ANIMATION_HEAL_SOURCES.take(HEAL_MAX_SOURCES)) {
    if (best?.isCompleteForRescue() == true) break
    val budget = healBudgetMs(deadlineMs)
    if (budget <= 0L) break
    val candidates =
      withTimeoutOrNull(budget) {
        client.searchOneAnimationSource(source, query)
      } ?: continue
    for (candidate in provenCandidates(knownTitle, candidates, null)) {
      val detailBudget = healBudgetMs(deadlineMs)
      if (detailBudget <= 0L) break
      val details =
        withTimeoutOrNull(detailBudget) {
          client.fetchDetails(candidate)
        }
      val data =
        (details as? NetworkResult.Success)?.data ?: continue
      if (AnimationBlacklist.isBlockedText(data.item.title) ||
        AnimationBlacklist.isBlockedTags(data.item.tags)
      ) {
        continue
      }
      val currentBest = best
      if (currentBest == null ||
        data.completenessScore() >
          currentBest.completenessScore()
      ) {
        best = data
      }
      if (best?.isCompleteForRescue() == true) break
    }
  }
    if (best != null) break
  }
  val winner = best ?: return null
  val item = winner.item
  val entry =
    HentaiFallbackEntry(
      domainId = domainId,
      source = item.source,
      displayTitle = knownTitle,
      episodeNumber = item.episodeNumber.coerceAtLeast(1),
      pageUrl = item.pageUrl,
      posterUrl =
        validAdultPosterUrl(item.posterUrl)
          ?: validAdultPosterUrl(knownPosterUrl),
      isAnimation = true,
      rawId = item.rawId,
      durationSeconds = item.durationSeconds,
      views = item.views,
      tags = AnimationBlacklist.cleanTags(item.tags),
      publishedAtUnix = item.publishedAtUnix,
      description = item.description,
      episodePageUrls = winner.episodePageUrls,
      episodeTitles = winner.episodeTitles,
      detailsEnriched = true,
    )
  if (AnimationBlacklist.isBlockedTags(entry.tags)) return null
  val effective = registerFallbackEntry(entry)
  saveFallbackRegistry()
  DiagLogger.log(
    "RESCUE252",
    "animation id=$domainId ok episodes=" +
      "${entry.episodePageUrls.size}",
  )
  return NetworkResult.Success(
    fallbackEntryToAnime(effective.copy(domainId = domainId)),
  )
}

/**
 * fix252: one title rescue for every adult section, called
 * ONLY after the section's own id/registry/catalog path
 * failed (details load and manual «آپدیت» alike). Hentai
 * reuses the catalog-less known-card path (six fallback
 * sources + WP merge); animation walks its own sources;
 * film walks the sex-video sources. Section boundaries and
 * the blacklist are hard: a blocked known title rescues
 * nothing, and no section ever answers for another.
 */
suspend fun AdultResolver.rescueAdultDetailsByTitle(
  domainId: Int,
  knownTitle: String?,
  knownPosterUrl: String? = null,
): NetworkResult<Anime>? {
  val title = knownTitle?.trim().takeIf { !it.isNullOrBlank() }
    ?: return null
  if (AnimationBlacklist.isBlockedText(title)) return null
  return try {
    // Old animation rows minted in the hentai-fallback range
    // keep their section: a registered animation entry
    // rescues from the animation sources even under that id.
    if (SourceIds.isHentaiFallbackId(domainId) &&
      fallbackEntryFor(domainId)?.isAnimation == true
    ) {
      return rescueAnimationByTitle(domainId, title, knownPosterUrl)
    }
    when (SourceIds.kindOf(domainId)) {
      SourceIds.SourceKind.HANIME,
      SourceIds.SourceKind.HENTAI_FALLBACK -> {
        val rescued = fetchDetailsWithoutCatalog(domainId, title)
        val data = (rescued as? NetworkResult.Success)?.data
        if (data != null && data.coverImageUrl.isNullOrBlank()) {
          val poster = validAdultPosterUrl(knownPosterUrl)
          if (poster != null) {
            NetworkResult.Success(
              data.copy(
                coverImageUrl = poster,
                bannerImageUrl = poster,
              ),
            )
          } else {
            rescued
          }
        } else {
          rescued
        }
      }
      SourceIds.SourceKind.ANIMATION ->
        rescueAnimationByTitle(domainId, title, knownPosterUrl)
      SourceIds.SourceKind.SEXVIDEO ->
        sexVideoResolver
          ?.rescueDetailsByTitle(domainId, title, knownPosterUrl)
          ?.let { NetworkResult.Success(it) }
      else -> null
    }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

/**
 * fix252: animation playback can never enter the hentai
 * fallback chain. A healthy registered animation entry
 * plays exactly as before (own source, then the animation
 * cross-source walk inside [AdultResolver.resolveStreams]).
 * A missing, crossed (isAnimation disagrees with the id
 * range) or synthetic healed-poster entry title-rescues
 * inside the animation sources only — the synthetic item's
 * source is HANIME so no animation source is excluded as
 * "own", and its blank page URL excludes no candidate.
 * Nothing proven means an honest error, never a hentai
 * substitute.
 */
suspend fun AdultResolver.resolveAnimationStreamsByTitle(
  anime: Anime,
  episodeNumber: Int,
  excludedSources: Set<StreamingSource>,
): NetworkResult<ResolvedStreamsResult> {
  val entry = fallbackEntryFor(anime.id)
  val healthy =
    entry != null && entry.isAnimation &&
      (entry.pageUrl.startsWith("https://") ||
        entry.pageUrl.startsWith("http://"))
  if (healthy) {
    return resolveStreams(
      anime,
      episodeNumber,
      seasonNumber = null,
      excludedSources = excludedSources,
    )
  }
  val title = anime.displayTitle.trim()
  if (title.isBlank() ||
    AnimationBlacklist.isBlockedText(title) ||
    AnimationBlacklist.isBlockedTags(anime.genres)
  ) {
    return NetworkResult.Error(NetworkFailure.NotFound())
  }
  val client = animationClient
    ?: return NetworkResult.Error(
      NetworkFailure.SourceUnavailable(),
    )
  val synthetic =
    AnimationItem(
      source = StreamingSource.HANIME,
      rawId = "",
      title = title,
      pageUrl = "",
      posterUrl = anime.coverImageUrl,
      tags = anime.genres,
      episodeNumber = episodeNumber.coerceAtLeast(1),
    )
  return client.resolveCrossSource(
    item = synthetic,
    episodeNumber = episodeNumber,
    excludedSources = excludedSources,
  )
    ?: NetworkResult.Error(
      NetworkFailure.NotAvailableInAnySource(),
    )
}
