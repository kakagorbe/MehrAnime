package com.example.data.repository

import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.BolbolIndexEntry
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.TitleCleaner
import com.example.data.remote.streaming.TitleNormalizer
import com.example.domain.model.Anime
import com.example.domain.model.AnimeFormat
import com.example.domain.model.AnimeStatus
import com.example.domain.model.Episode
import com.example.domain.model.PagedAnimeResult
import com.example.domain.repository.AnimeRepository.SourceHomeFeeds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// fix228: Bolbol Jan fallback for the normal-anime home / browse /
// similar / details paths, split from AnimeRepositoryImpl (same
// pattern as AnimeRepositorySearchGenres / AnimeRepositoryPosters).
//
// Why: animex.pro currently serves another domain's certificate plus
// a placeholder page (verified 2026-12-13), so every Animex-only row
// errors. This file is the "beside Animex, never instead of it" net:
// callers in the Impl only reach it after an Animex Error (or a
// missing Animex client), only empty rows are filled from it, and
// its results are never stored in the Animex caches — so Animex
// coming back is visible on the very next load and the healthy path
// makes zero extra requests. AniVault deliberately mints no cards
// here (it has no id range / poster / genre data); it keeps its
// existing episode-union + playback roles.
//
// Probe of the live index shape (39,179 entries, copy of 2026-12-06):
// the index is Bolbol's WHOLE catalog (movies/series of every kind),
// not anime-only — only entries carrying the «انیمه» genre are anime
// (3,132; 3,094 of them subtitled). «انیمیشن» alone is mostly
// western animation and is NOT used as the anime gate. A larger
// postId is NOT newer (top-100 by postId vs by post_date overlap
// only 16/100), so freshness sorts on the index's own post_date
// field, which the client now parses (plus countries).

private const val BOLBOL_FALLBACK_TIMEOUT_MS = 30_000L
private const val BOLBOL_HOME_ROW_SIZE = 30
private const val BOLBOL_BROWSE_PAGE_SIZE = 20
private const val BOLBOL_MAX_SEARCH_HITS = 10
private const val BOLBOL_MAX_SIMILAR = 10
private const val BOLBOL_MAX_TITLE_CANDIDATES = 3

// Genre spellings the two catalogs use for the same genre, keyed by
// the normalized Animex-side name (see normalizeGenreName). Only
// aliases proven against the probed index vocabulary are listed;
// a selected genre with no Bolbol equivalent (e.g. «اچی»,
// «دختر جادویی») honestly matches nothing instead of guessing.
private val BOLBOL_GENRE_ALIASES: Map<String, List<String>> =
  mapOf(
    "معمایی" to listOf("رازآلود"),
    "موسیقی" to listOf("آهنگ", "موزیکال"),
    "ماوراءالطبیعه" to listOf("فراطبیعی", "ماورایی"),
    "برشیاززندگی" to listOf("زندگی"),
    "روانشناختی" to listOf("روانشناختی"),
  )

/** Normalized genre names on a Bolbol entry that satisfy [selected]. */
internal fun AnimeRepositoryImpl.bolbolGenreNormsFor(selected: String): Set<String> {
  val norm = normalizeGenreName(selected)
  val aliases = BOLBOL_GENRE_ALIASES[norm].orEmpty()
  return (listOf(norm) + aliases.map(::normalizeGenreName)).toSet()
}

private fun AnimeRepositoryImpl.entryMatchesGenre(
  entry: BolbolIndexEntry,
  selected: String,
): Boolean {
  val accepted = bolbolGenreNormsFor(selected)
  return entry.genres.any { normalizeGenreName(it) in accepted }
}

/**
 * One Bolbol index entry as a domain card, or null when it cannot be
 * encoded / shown: postId outside the id range, blank titles, or a
 * dub-only post (dub was removed app-wide; a post without subtitles
 * never becomes a card). Year / IMDb score / country / format land
 * on the card (the old search mapper dropped year+score); status
 * and episode count stay unknown — the index does not carry them
 * and they are never guessed here. Callers that filtered by a
 * heuristic status row stamp that status themselves.
 */
internal fun BolbolIndexEntry.toBolbolAnime(): Anime? {
  if (postId < 1 || postId > 999_999) return null
  if (!hasSubtitle) return null
  val cleanTitle =
    title.trim()
      .removePrefix("انیمه ")
      .removePrefix("انیمیشن ")
      .trim()
  val display = faTitle.trim().ifBlank { cleanTitle }
  if (display.isBlank()) return null
  val romaji = cleanTitle.ifBlank { display }
  return Anime(
    id = SourceIds.bolbolDomainId(postId.toInt()),
    romajiTitle = romaji,
    englishTitle = romaji.takeIf { it.isNotBlank() },
    displayTitle = display,
    synonyms =
      listOf(faTitle.trim(), normalizedTitle.trim(), title.trim())
        .filter { it.isNotBlank() && it != display && it != romaji }
        .distinct(),
    format =
      when (type) {
        "movies" -> AnimeFormat.MOVIE
        "series" -> AnimeFormat.TV
        else -> AnimeFormat.UNKNOWN
      },
    seasonYear = year?.takeIf { it in 1900..2030 },
    averageScore = imdbRate?.takeIf { it > 0.0 }
      ?.let { (it * 10).toInt().coerceIn(0, 100) },
    genres = genres.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
    countryOfOrigin = countries.firstOrNull { it.isNotBlank() }?.trim(),
    coverImageUrl = bolbolPosterUrl(thumb),
  )
}

/**
 * The anime slice of the Bolbol index: subtitled, «انیمه»-genre,
 * encodable entries only. Null when there is no Bolbol client, the
 * index cannot be loaded inside the cap (cold 28 MB download), or
 * the slice is empty — the caller then keeps its original Animex
 * error instead of inventing rows. Sorting/filtering 3k entries is
 * cheap; the index load itself is the only slow part and is capped
 * so a dead network cannot spin the home screen forever.
 */
internal suspend fun AnimeRepositoryImpl.bolbolAnimeCatalog():
  List<BolbolIndexEntry>? {
  val client = bolbolJanClient ?: return null
  val entries =
    withTimeoutOrNull(BOLBOL_FALLBACK_TIMEOUT_MS) {
      client.loadIndexEntries()
    } ?: return null
  if (entries.isEmpty()) return null
  return withContext(Dispatchers.Default) {
    entries.filter { entry ->
      entry.hasSubtitle &&
        entry.postId >= 1 && entry.postId <= 999_999 &&
        entry.genres.any { normalizeGenreName(it) == "انیمه" } &&
        (entry.faTitle.isNotBlank() || entry.title.isNotBlank())
    }.takeIf { it.isNotEmpty() }
  }
}

private fun List<BolbolIndexEntry>.byFreshness(): List<BolbolIndexEntry> =
  sortedWith(
    compareByDescending<BolbolIndexEntry> { it.postDate.orEmpty() }
      .thenByDescending { it.postId },
  )

private fun List<BolbolIndexEntry>.byRating(): List<BolbolIndexEntry> =
  sortedWith(
    compareByDescending<BolbolIndexEntry> { it.imdbRate ?: 0.0 }
      .thenByDescending { it.postDate.orEmpty() }
      .thenByDescending { it.postId },
  )

private fun List<BolbolIndexEntry>.toCards(
  status: AnimeStatus? = null,
): List<Anime> =
  mapNotNull { entry ->
    entry.toBolbolAnime()?.let { card ->
      if (status == null) card else card.copy(status = status)
    }
  }.distinctBy { it.id }

/**
 * Home rows built from the Bolbol anime catalog. The index has no
 * popularity / airing fields, so the mapping is an honest heuristic
 * over what it does carry (post_date, year, IMDb rate, type):
 * - latest: freshest post_date first (recently added/updated posts).
 * - trending (hero): recent years, rated 7+, best rated first.
 * - topRated: IMDb rate first.
 * - weekly: the next slice of latest, so it is not a copy of it.
 * - airing: series from the newest catalog years, freshest first.
 * - completed: movies + older series, rated, freshest first.
 * Airing/completed cards carry the row's status (the row label is
 * the claim; see the heuristic note above). Null = no catalog.
 */
internal suspend fun AnimeRepositoryImpl.bolbolHomeFeeds(): SourceHomeFeeds? {
  val catalog = bolbolAnimeCatalog() ?: return null
  return withContext(Dispatchers.Default) {
    val maxYear =
      catalog.mapNotNull { it.year?.takeIf { year -> year in 1900..2030 } }
        .maxOrNull() ?: 0
    val latest = catalog.byFreshness()
    val trendingPool =
      catalog
        .filter {
          (it.year ?: 0) >= maxYear - 3 && (it.imdbRate ?: 0.0) >= 7.0
        }
        .byRating()
    val trending =
      (trendingPool + latest)
        .distinctBy { it.postId }
        .take(BOLBOL_HOME_ROW_SIZE)
    val airing =
      catalog
        .filter { it.type == "series" && (it.year ?: 0) >= maxYear - 1 }
        .byFreshness()
        .take(BOLBOL_HOME_ROW_SIZE)
    val completed =
      catalog
        .filter {
          it.type == "movies" ||
            (it.type == "series" && (it.year ?: Int.MAX_VALUE) <= maxYear - 3)
        }
        .filter { (it.imdbRate ?: 0.0) >= 7.0 }
        .byFreshness()
        .take(BOLBOL_HOME_ROW_SIZE)
    SourceHomeFeeds(
      trending = trending.toCards(),
      latest = latest.take(BOLBOL_HOME_ROW_SIZE).toCards(),
      topRated =
        catalog.filter { (it.imdbRate ?: 0.0) > 0.0 }
          .byRating()
          .take(BOLBOL_HOME_ROW_SIZE)
          .toCards(),
      weekly =
        latest.drop(BOLBOL_HOME_ROW_SIZE)
          .take(BOLBOL_HOME_ROW_SIZE)
          .toCards(),
      airing = airing.toCards(AnimeStatus.RELEASING),
      completed = completed.toCards(AnimeStatus.FINISHED),
      featured = trending.take(10).toCards(),
    )
  }
}

/**
 * Browse / genre / country page from the Bolbol catalog, with the
 * same criteria the Animex browse was asked for: genres are a hard
 * AND (alias-aware), excluded genres are a hard NONE, year is exact,
 * countries are ANY-of (or NONE-of in exclude mode), status uses
 * the home-row heuristic, rating sort is IMDb-first and every other
 * sort is freshness-first. Pages of 20 with a real hasNextPage.
 * Cards are stamped with the selected genre spellings and the
 * matched country so the search screen's exact-match client filter
 * keeps rows this fallback already proved. Null = no catalog; an
 * empty page means the catalog answered and nothing matched.
 */
internal suspend fun AnimeRepositoryImpl.bolbolBrowse(
  sort: List<String>,
  status: String?,
  includedGenres: List<String>,
  excludedGenres: List<String>,
  year: Int?,
  page: Int,
  countries: List<String> = emptyList(),
  countryExclude: Boolean = false,
): PagedAnimeResult? {
  val catalog = bolbolAnimeCatalog() ?: return null
  return withContext(Dispatchers.Default) {
    val maxYear =
      catalog.mapNotNull { it.year?.takeIf { y -> y in 1900..2030 } }
        .maxOrNull() ?: 0
    val countryNorms = countries.map(::normalizeGenreName).toSet()
    val filtered =
      catalog.filter { entry ->
        includedGenres.all { entryMatchesGenre(entry, it) } &&
          excludedGenres.none { entryMatchesGenre(entry, it) } &&
          (year == null || entry.year == year) &&
          when (status) {
            "RELEASING" ->
              entry.type == "series" && (entry.year ?: 0) >= maxYear - 1
            "FINISHED" ->
              entry.type == "movies" ||
                (entry.type == "series" &&
                  (entry.year ?: Int.MAX_VALUE) <= maxYear - 3)
            else -> true
          } &&
          (
            countryNorms.isEmpty() ||
              if (countryExclude) {
                entry.countries.none {
                  normalizeGenreName(it) in countryNorms
                }
              } else {
                entry.countries.any {
                  normalizeGenreName(it) in countryNorms
                }
              }
            )
      }
    val ratingSort =
      sort.firstOrNull() in listOf("SCORE_DESC", "POPULARITY_DESC")
    val ordered = if (ratingSort) filtered.byRating() else filtered.byFreshness()
    val safePage = page.coerceAtLeast(1)
    val fromIndex = (safePage - 1) * BOLBOL_BROWSE_PAGE_SIZE
    val pageEntries =
      if (fromIndex >= ordered.size) {
        emptyList()
      } else {
        ordered.subList(
          fromIndex,
          minOf(fromIndex + BOLBOL_BROWSE_PAGE_SIZE, ordered.size),
        )
      }
    val stampedStatus =
      when (status) {
        "RELEASING" -> AnimeStatus.RELEASING
        "FINISHED" -> AnimeStatus.FINISHED
        else -> null
      }
    val items =
      pageEntries.mapNotNull { entry ->
        entry.toBolbolAnime()?.let { card ->
          val matchedCountry =
            if (countryNorms.isEmpty() || countryExclude) {
              card.countryOfOrigin
            } else {
              countries.firstOrNull { selected ->
                entry.countries.any {
                  normalizeGenreName(it) == normalizeGenreName(selected)
                }
              } ?: card.countryOfOrigin
            }
          card.copy(
            status = stampedStatus ?: card.status,
            genres = (card.genres + includedGenres).distinct(),
            countryOfOrigin = matchedCountry,
          )
        }
      }.distinctBy { it.id }
    val lastPage =
      if (ordered.isEmpty()) {
        safePage
      } else {
        (ordered.size + BOLBOL_BROWSE_PAGE_SIZE - 1) /
          BOLBOL_BROWSE_PAGE_SIZE
      }
    PagedAnimeResult(
      items = items,
      currentPage = safePage,
      lastPage = lastPage,
      hasNextPage = fromIndex + BOLBOL_BROWSE_PAGE_SIZE < ordered.size,
    )
  }
}

/**
 * Similar titles from the Bolbol catalog: shared-genre count first
 * (alias-aware), then IMDb rate, then freshness. When the base
 * genres are unknown (Filmjoo details carry none and the Animex
 * resolve just failed), they are taken from the identity-proven
 * Bolbol hit for the same title first. Franchise relatives are
 * excluded with the same title-form rule as the Animex path.
 * Empty = no catalog / no genre data / nothing shared.
 */
internal suspend fun AnimeRepositoryImpl.bolbolSimilar(
  base: Anime,
  queryGenres: List<String>,
): List<Anime> {
  var genres =
    queryGenres.filter {
      it.isNotBlank() && normalizeGenreName(it) !in GENERIC_GENRE_NAMES
    }
  if (genres.isEmpty()) {
    genres = bolbolGenresForTitle(base)
  }
  if (genres.isEmpty()) return emptyList()
  val catalog = bolbolAnimeCatalog() ?: return emptyList()
  return withContext(Dispatchers.Default) {
    val baseForms = titleForms(base)
    catalog
      .map { entry ->
        entry to genres.count { entryMatchesGenre(entry, it) }
      }
      .filter { (_, shared) -> shared > 0 }
      .sortedWith(
        compareByDescending<Pair<BolbolIndexEntry, Int>> { it.second }
          .thenByDescending { it.first.imdbRate ?: 0.0 }
          .thenByDescending { it.first.postDate.orEmpty() },
      )
      .mapNotNull { (entry, _) -> entry.toBolbolAnime() }
      .filter { it.id != base.id }
      .filterNot { hit ->
        val hitForms = titleForms(hit)
        baseForms.any { baseForm ->
          hitForms.any { hitForm -> isRelativeTitlePair(baseForm, hitForm) }
        }
      }
      .distinctBy { TitleNormalizer.normalizeSearchText(it.displayTitle) }
      .take(BOLBOL_MAX_SIMILAR)
  }
}

/** Genres of the identity-proven Bolbol hit for [base], or empty. */
private suspend fun AnimeRepositoryImpl.bolbolGenresForTitle(
  base: Anime,
): List<String> {
  val client = bolbolJanClient ?: return emptyList()
  val queries =
    listOf(base.displayTitle, base.romajiTitle, base.englishTitle)
      .mapNotNull { it?.takeIf { title -> title.isNotBlank() } }
      .map { TitleCleaner.cleanTitleForDisplay(it) }
      .filter { it.isNotBlank() }
      .distinct()
  val knownTitles =
    (base.titleCandidates + base.displayTitle)
      .filter { it.isNotBlank() }
      .distinct()
  for (query in queries) {
    val hits =
      try {
        withTimeoutOrNull(BOLBOL_FALLBACK_TIMEOUT_MS) {
          client.searchIndex(query)
        }.orEmpty()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        emptyList()
      }
    val proven =
      hits.firstOrNull { hit ->
        hit.hasSubtitle &&
          listOf(hit.title, hit.faTitle, hit.normalizedTitle)
            .filter { it.isNotBlank() }
            .any { hitTitle ->
              knownTitles.any { TitleNormalizer.isDuplicate(hitTitle, it) }
            }
      } ?: continue
    val genres =
      proven.genres
        .map { it.trim() }
        .filter {
          it.isNotBlank() && normalizeGenreName(it) !in GENERIC_GENRE_NAMES
        }
        .distinct()
    if (genres.isNotEmpty()) return genres
  }
  return emptyList()
}

/** Bolbol Jan search over the downloaded index (best-match first). */
internal suspend fun AnimeRepositoryImpl.searchBolbol(
  query: String,
): List<Anime>? {
  val client = bolbolJanClient ?: return null
  val hits =
    try {
      client.searchIndex(query)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      return null
    }.take(BOLBOL_MAX_SEARCH_HITS)
  // fix228: the shared mapper — year/score/country now land on
  // search cards too, and dub-only hits never become cards.
  return hits.mapNotNull { it.toBolbolAnime() }
}

/**
 * Bolbol Jan details — `fetchPostDetails` (title/thumb/year/imdb/
 * genres + episode list parsed from post-page links). No synopsis:
 * the post details carry none, so the description stays null rather
 * than guessed. fix228: moved here from the Impl (payload cap) and
 * the cover now goes through the same poster normalization as the
 * search/home cards instead of the raw index thumb.
 */
internal suspend fun AnimeRepositoryImpl.bolbolDetails(
  domainId: Int,
): NetworkResult<Anime> {
  val client = bolbolJanClient
    ?: return NetworkResult.Error(
      NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
    )
  val postId = SourceIds.bolbolPostId(domainId)
    ?: return NetworkResult.Error(NetworkFailure.NotFound())
  return when (val result = client.fetchPostDetails(postId)) {
    is NetworkResult.Success -> {
      val details = result.data
      val cleanTitle =
        details.title.trim()
          .removePrefix("انیمه ")
          .removePrefix("انیمیشن ")
          .trim()
      val display =
        details.faTitle.trim().takeIf { it.isNotBlank() }
          ?: cleanTitle
      val episodes =
        details.episodes
          .distinctBy { it.season to it.number }
          .filter { it.number > 0 }
          .sortedWith(compareBy({ it.season }, { it.number }))
          .map { ref ->
            Episode(
              animeId = domainId,
              episodeNumber = ref.number,
              title = "",
              seasonNumber = ref.season,
            )
          }
      NetworkResult.Success(
        Anime(
          id = domainId,
          romajiTitle = cleanTitle.takeIf { it.isNotBlank() } ?: display,
          englishTitle = cleanTitle.takeIf { it.isNotBlank() },
          displayTitle = display,
          synonyms =
            listOf(details.faTitle, details.title)
              .filter { it.isNotBlank() && it != display },
          seasonYear = details.year?.takeIf { it in 1900..2030 },
          averageScore = details.imdbRate?.let {
            (it * 10).toInt().coerceIn(0, 100)
          },
          genres = details.genres,
          coverImageUrl = bolbolPosterUrl(details.thumb),
          episodesCount =
            episodes.maxOfOrNull { it.episodeNumber },
          episodes = episodes,
        )
      )
    }
    is NetworkResult.Error -> result
  }
}

/**
 * fix228: details rescue. When the id's own source errors (Animex
 * down, a dead Filmjoo slug, a Bolbol post gone), the saved titles
 * for that id (watchlist / history / user mappings) are searched
 * across the normal sources and the first hit from a DIFFERENT
 * source whose identity is proven against a saved title
 * ([TitleNormalizer.isDuplicate], season numbers must not clash)
 * opens instead — one level only, dispatched straight to that
 * source's details so it can never loop back here. No saved title
 * or no proven hit returns the original error untouched: a wrong
 * title is never shown in place of the requested one. The rescued
 * Anime carries the other source's id, so episodes/playback use
 * that source's chain; the saved row keeps its original id.
 */
internal suspend fun AnimeRepositoryImpl.rescueDetailsFromSavedTitle(
  animeId: Int,
  originalKind: SourceIds.SourceKind,
  originalError: NetworkResult.Error,
  // fix230: the clicked card's title, tried BEFORE the saved
  // (DB) titles — a fresh card has no saved row, and its title
  // is exactly what the user just saw.
  seedTitle: String? = null,
  // fix252: the card's alternate titles, after the saved ones
  // (existing query order is preserved; alternates extend the
  // identity-proof set and, for a fresh card with no saved
  // titles, the queries themselves).
  seedTitles: List<String> = emptyList(),
): NetworkResult<Anime> {
  val titles =
    (listOfNotNull(seedTitle?.takeIf { it.isNotBlank() }) +
      legacyTitlesFor(animeId) +
      seedTitles.map { it.trim() }.filter { it.isNotEmpty() })
      .distinct()
  if (titles.isEmpty()) return originalError
  // fix230: sequential per source (Filmjoo -> Animex -> Bolbol
  // Jan, own source skipped) instead of the merged parallel
  // search: the first source that proves identity and answers
  // details wins, and later sources are never touched.
  // Overall budget: sequential, but never unbounded.
  val rescued = withTimeoutOrNull(30_000L) {
  for (query in titles.take(BOLBOL_MAX_TITLE_CANDIDATES)) {
    for (kind in NORMAL_SOURCE_ORDER) {
      if (kind == originalKind) continue
      val hits = searchNormalSource(kind, query) ?: continue
      val proven = hits.filter { hit ->
        SourceIds.kindOf(hit.id) == kind &&
          isProvenSameTitle(titles, null, hit)
      }
      for (hit in proven) {
        val details = normalDetailsForHit(hit)
        if (details is NetworkResult.Success) {
          return@withTimeoutOrNull details
        }
      }
    }
  }
  null
  }
  return rescued ?: originalError
}

internal fun seasonsDoNotClash(first: String, second: String): Boolean {
  val firstSeason = TitleCleaner.extractSeasonNumber(first)
  val secondSeason = TitleCleaner.extractSeasonNumber(second)
  return firstSeason == null || secondSeason == null ||
    firstSeason == secondSeason
}

/**
 * Legacy details (positive id — an old watchlist/history row from
 * the AniList era). The title is looked up from the watchlist row,
 * the history row and the user's title mappings, then
 * source-searched; the matched source Anime (its negative id) is
 * returned. No title anywhere -> Error NotFound (nothing is
 * invented). A source-search error is returned as-is — "sources
 * unreachable" is not "not found". fix228: moved here from the
 * Impl (payload cap); [legacyTitlesFor] is shared with the rescue.
 */
internal suspend fun AnimeRepositoryImpl.legacyDetails(
  animeId: Int,
  // fix230: seed (card) title before the saved titles, as in
  // the rescue above.
  seedTitle: String? = null,
  // fix252: card alternate titles, as in the rescue above.
  seedTitles: List<String> = emptyList(),
): NetworkResult<Anime> {
  val titles =
    (listOfNotNull(seedTitle?.takeIf { it.isNotBlank() }) +
      legacyTitlesFor(animeId) +
      seedTitles.map { it.trim() }.filter { it.isNotEmpty() })
      .distinct()
  if (titles.isEmpty()) return NetworkResult.Error(NetworkFailure.NotFound())
  // fix230: identity-proven, sequential, REAL details. The old
  // path returned the first merged search hit as-is — an
  // unproven card (possibly another title) with no episodes.
  // Now sources are tried in order, a hit must prove identity
  // against a known title, and its real details are fetched;
  // a failed details fetch falls to the next proven hit/source.
  var anySourceAnswered = false
  val found = withTimeoutOrNull(30_000L) {
  for (query in titles.take(BOLBOL_MAX_TITLE_CANDIDATES)) {
    for (kind in NORMAL_SOURCE_ORDER) {
      val hits = searchNormalSource(kind, query) ?: continue
      anySourceAnswered = true
      val proven = hits.filter { hit ->
        SourceIds.kindOf(hit.id) == kind &&
          isProvenSameTitle(titles, null, hit)
      }
      for (hit in proven) {
        val details = normalDetailsForHit(hit)
        if (details is NetworkResult.Success) {
          return@withTimeoutOrNull details
        }
      }
    }
  }
  null
  }
  if (found != null) return found
  return if (anySourceAnswered) {
    NetworkResult.Error(NetworkFailure.NotFound())
  } else {
    NetworkResult.Error(
      NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
    )
  }
}

/**
 * Titles known for a saved anime id, best first: the user's own
 * mappings (preferred source query, English, Romaji, Persian), then
 * the watchlist row (English, Romaji, display title), then the
 * history row's title. A DAO failure degrades to "that row has no
 * title" — a dead DAO must not fail the details call.
 */
internal suspend fun AnimeRepositoryImpl.legacyTitlesFor(
  animeId: Int,
): List<String> {
  val watchlist =
    runCatching { watchlistDao?.getByAnimeId(animeId) }.getOrNull()
  val mappings =
    runCatching { titleMappingDao.getForAnime(animeId) }.getOrNull().orEmpty()
  val historyTitle =
    runCatching {
      continueWatchingDao?.observeForAnime(animeId)?.first()?.animeTitle
    }.getOrNull()
  return buildList {
    mappings.forEach { mapping ->
      mapping.preferredSourceQuery?.takeIf { it.isNotBlank() }?.let(::add)
      mapping.englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
      mapping.romajiTitle?.takeIf { it.isNotBlank() }?.let(::add)
      mapping.persianTitle.takeIf { it.isNotBlank() }?.let(::add)
    }
    watchlist?.englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
    watchlist?.romajiTitle?.takeIf { it.isNotBlank() }?.let(::add)
    watchlist?.title?.takeIf { it.isNotBlank() }?.let(::add)
    historyTitle?.takeIf { it.isNotBlank() }?.let(::add)
  }.distinct()
}

/**
 * The base genres for similar titles, as the server spells them
 * (Persian, e.g. "اکشن") — the details' own genres when the source
 * reported any, otherwise resolved through Animex (see
 * [resolveAnimexGenres]). Generic tags carry no signal and are
 * dropped. Empty means "no genre data anywhere" yet — the Bolbol
 * similar path then tries its own identity hit. fix228: moved
 * here from the Impl (payload cap).
 */
internal suspend fun AnimeRepositoryImpl.usableGenres(
  base: Anime,
): List<String> {
  val direct =
    base.genres
      .map { it.trim() }
      .filter { it.isNotBlank() && normalizeGenreName(it) !in GENERIC_GENRE_NAMES }
      .distinct()
  if (direct.isNotEmpty()) return direct
  return resolveAnimexGenres(base)
}

/**
 * Resolve a title's genres through Animex when the details carry
 * none (Filmjoo). Search by the cleaned title, take the first hit
 * whose title is the same title in any script
 * ([TitleNormalizer.isDuplicate]), then read its genres from the
 * item details. Nothing matched, or any failure, is an empty list
 * — never a guessed genre. fix228: moved here from the Impl.
 */
internal suspend fun AnimeRepositoryImpl.resolveAnimexGenres(
  base: Anime,
  keepGeneric: Boolean = false,
): List<String> {
  val client = animexApiClient ?: return emptyList()
  val queries =
    listOf(base.displayTitle, base.romajiTitle, base.englishTitle)
      .mapNotNull { it?.takeIf { title -> title.isNotBlank() } }
      .map { TitleCleaner.cleanTitleForDisplay(it) }
      .filter { it.isNotBlank() }
      .distinct()
  for (query in queries) {
    val hits =
      try {
        client.search(query)
      } catch (t: Throwable) {
        if (t is CancellationException) throw t
        continue
      }
    val best =
      hits.firstOrNull { hit ->
        listOf(base.displayTitle, base.romajiTitle, base.englishTitle).any { baseTitle ->
          baseTitle != null &&
            (
              TitleNormalizer.isDuplicate(hit.title, baseTitle) ||
                (
                  hit.titleFa.isNotBlank() &&
                    TitleNormalizer.isDuplicate(hit.titleFa, baseTitle)
                  )
              )
        }
      } ?: continue
    val details = client.fetchItemDetails(best.id)
    if (details is NetworkResult.Success) {
      val genres =
        details.data.genres
          .map { it.trim() }
          .filter {
            it.isNotBlank() &&
              (keepGeneric || normalizeGenreName(it) !in GENERIC_GENRE_NAMES)
          }
          .distinct()
      if (genres.isNotEmpty()) return genres
    }
  }
  return emptyList()
}
