package com.example.data.remote.adult

import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.StreamingSource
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

/** Home/see-all feeds from the WordPress sources, or null. */
internal suspend fun AdultResolver.wpFallbackFeeds(
  limit: Int?,
): AdultFeeds? {
  val rows = wpFallbackRows(emptySet(), pages = if (limit == null) 3 else 1)
  if (rows.isEmpty()) return null
  val capped = if (limit == null) rows else rows.take(limit)
  // No view counts on these listings: trending and newest
  // carry the same real rows, nothing invented.
  return AdultFeeds(trending = capped, newest = capped)
}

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
): HentaiFallbackEntry {
  if (entry.episodePageUrls.isNotEmpty()) return entry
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
  val enriched =
    entry.copy(
      episodePageUrls = sorted.map { it.second },
      episodeTitles = sorted.map { "" },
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
    NetworkResult.Success(card)
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

