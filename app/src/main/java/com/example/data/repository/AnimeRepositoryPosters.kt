package com.example.data.repository

import com.example.data.remote.adult.healPoster
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.normalizePosterUrl
import com.example.data.remote.streaming.usablePosterUrl
import com.example.domain.model.Anime
import com.example.domain.model.BOLBOL_POSTER_BASE
import com.example.domain.model.repairStoredPosterUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

// fix218: poster helpers split from AnimeRepositoryImpl for the push
// payload cap (same pattern as AnimeRepositorySearchGenres). The
// Bolbol index thumb was parsed but never put on search cards, and
// mergeSearchHits dropped a duplicate hit's poster, so Bolbol-only
// hits and posterless kept cards rendered black.
//
// fix230: sequential cross-source poster/details fallback. The
// Bolbol thumb is relative (/wp-content/uploads/...) and lives on
// majnoonbazar.ir, not on the site host uuploadi.ir (404 there,
// 200 on majnoonbazar — verified live), so relative thumbs are
// built on BOLBOL_POSTER_BASE and stored URLs are repaired. A
// poster that still fails at load time falls to the same item's
// poster from the next source (posterAlternates / borrow), and
// empty details fields are filled from the next identity-proven
// source — sequentially, only after a real failure, never on the
// healthy path.

/** Normalized Bolbol index thumb (relative -> majnoonbazar, placeholder rejected). */
internal fun bolbolPosterUrl(raw: String?): String? =
  repairStoredPosterUrl(normalizePosterUrl(raw, BOLBOL_POSTER_BASE))

/** Normalized Animex poster/backdrop URL. */
internal fun animexPosterUrl(raw: String?): String? =
  repairStoredPosterUrl(normalizePosterUrl(raw, AnimexApiClient.ANIMEX_BASE))

/** [raw] repaired, then kept only when it is a usable absolute URL. */
internal fun usableRepairedPosterUrl(raw: String?): String? =
  usablePosterUrl(repairStoredPosterUrl(raw))

/**
 * fix218: merge a duplicate search hit into the kept card — synonyms
 * (precomputed by the caller), genres union, and poster borrow: a
 * kept card whose cover/banner is missing or unusable (blank,
 * relative, data:/placeholder) takes the duplicate's usable one, so
 * the first source's posterless hit no longer blacks out the card.
 * A usable kept poster is never replaced.
 *
 * fix230: the duplicate's posters are ALSO kept as
 * [Anime.posterAlternates] even when the kept poster is usable —
 * usability here only means "well-formed URL"; whether the host
 * actually serves it is known at load time, and the card falls
 * through to these alternates on a real load error.
 */
internal fun Anime.withDuplicateHit(
  hit: Anime,
  mergedSynonyms: List<String>,
): Anime {
  val cover =
    usableRepairedPosterUrl(coverImageUrl)
      ?: usableRepairedPosterUrl(hit.coverImageUrl)
      ?: usableRepairedPosterUrl(hit.bannerImageUrl)
      ?: repairStoredPosterUrl(coverImageUrl)
  val banner =
    usableRepairedPosterUrl(bannerImageUrl)
      ?: usableRepairedPosterUrl(hit.bannerImageUrl)
      ?: usableRepairedPosterUrl(hit.coverImageUrl)
      ?: repairStoredPosterUrl(bannerImageUrl)
  val alternates =
    (
      posterAlternates +
        listOfNotNull(hit.coverImageUrl, hit.bannerImageUrl) +
        hit.posterAlternates
      )
      .mapNotNull { usableRepairedPosterUrl(it) }
      .filter { it != cover && it != banner }
      .distinct()
  return copy(
    // fix236: borrow the duplicate copy's year/date so the
    // freshness tiebreak sees it (identity already proven).
    seasonYear = seasonYear ?: hit.seasonYear,
    publishedAtUnix = publishedAtUnix ?: hit.publishedAtUnix,
    synonyms = mergedSynonyms,
    genres = (genres + hit.genres)
      .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
    coverImageUrl = cover,
    bannerImageUrl = banner,
    posterAlternates = alternates,
  )
}

/** fix230: repair every poster URL on a details/card result. */
internal fun Anime.withRepairedPosters(): Anime =
  copy(
    coverImageUrl = repairStoredPosterUrl(coverImageUrl),
    bannerImageUrl = repairStoredPosterUrl(bannerImageUrl),
    posterAlternates =
      posterAlternates.mapNotNull { repairStoredPosterUrl(it) }.distinct(),
  )

private const val POSTER_SEARCH_TIMEOUT_MS = 10_000L
private const val POSTER_BOLBOL_SEARCH_TIMEOUT_MS = 15_000L
private const val POSTER_MAX_TITLE_QUERIES = 3
private const val BORROW_POSTER_BUDGET_MS = 25_000L
private const val FILL_DETAILS_BUDGET_MS = 20_000L

/** Normal sources in fallback order (Filmjoo, Animex, Bolbol Jan). */
internal val NORMAL_SOURCE_ORDER =
  listOf(
    SourceIds.SourceKind.FILMJOO,
    SourceIds.SourceKind.ANIMEX,
    SourceIds.SourceKind.BOLBOL_JAN,
  )

/**
 * fix230 identity proof for a cross-source hit: a duplicate title
 * ([TitleNormalizer.isDuplicate]) whose season does not clash,
 * and the year must match when both sides know it. Anything less
 * is a different title and is never borrowed from.
 */
internal fun isProvenSameTitle(
  knownTitles: List<String>,
  knownYear: Int?,
  hit: Anime,
): Boolean {
  if (knownYear != null && hit.seasonYear != null &&
    knownYear != hit.seasonYear
  ) {
    return false
  }
  val hitTitles = (hit.titleCandidates + hit.displayTitle)
    .filter { it.isNotBlank() }
  return hitTitles.any { hitTitle ->
    knownTitles.any { known ->
      TitleNormalizer.isDuplicate(hitTitle, known) &&
        seasonsDoNotClash(hitTitle, known)
    }
  }
}

/** One source's search, time-boxed; null = that source failed. */
internal suspend fun AnimeRepositoryImpl.searchNormalSource(
  kind: SourceIds.SourceKind,
  query: String,
): List<Anime>? =
  try {
    when (kind) {
      SourceIds.SourceKind.FILMJOO ->
        withTimeoutOrNull(POSTER_SEARCH_TIMEOUT_MS) { searchFilmjoo(query) }
      SourceIds.SourceKind.ANIMEX ->
        withTimeoutOrNull(POSTER_SEARCH_TIMEOUT_MS) { searchAnimex(query) }
      SourceIds.SourceKind.BOLBOL_JAN ->
        withTimeoutOrNull(POSTER_BOLBOL_SEARCH_TIMEOUT_MS) {
          searchBolbol(query)
        }
      else -> null
    }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }

/** Real details for a proven hit, dispatched to its own source. */
internal suspend fun AnimeRepositoryImpl.normalDetailsForHit(
  hit: Anime,
): NetworkResult<Anime>? =
  when (SourceIds.kindOf(hit.id)) {
    SourceIds.SourceKind.FILMJOO -> filmjooDetails(hit.id)
    SourceIds.SourceKind.ANIMEX ->
      SourceIds.animexId(hit.id)?.let { animexDetails(it) }
    SourceIds.SourceKind.BOLBOL_JAN -> bolbolDetails(hit.id)
    else -> null
  }

/**
 * fix230: borrow a poster for a NORMAL title from the next
 * source, sequentially (Filmjoo -> Animex -> Bolbol Jan, the
 * card's own source skipped). Called only after a real poster
 * failure (missing cover, or the hero reported every candidate
 * dead) — never speculatively. Identity is proven per hit
 * ([isProvenSameTitle]); the result (and a short-lived miss) is
 * cached for the session so reopening the page does not re-run
 * the chain.
 */
internal suspend fun AnimeRepositoryImpl.borrowNormalPoster(
  animeId: Int,
  seedTitle: String?,
  seedYear: Int?,
  // fix252: alternate known titles for the identity proof.
  seedTitles: List<String> = emptyList(),
): String? {
  val now = System.currentTimeMillis()
  synchronized(borrowPosterCache) {
    borrowPosterCache[animeId]
      ?.takeIf { now < it.first }
      ?.let { return it.second }
  }
  val ownKind = SourceIds.kindOf(animeId)
  val titles =
    (listOfNotNull(seedTitle?.takeIf { it.isNotBlank() }) +
      legacyTitlesFor(animeId) +
      seedTitles.map { it.trim() }.filter { it.isNotEmpty() })
      .distinct()
      .take(POSTER_MAX_TITLE_QUERIES)
  var borrowed: String? = null
  if (titles.isNotEmpty()) {
    // Overall budget: sequential must not mean unbounded.
    withTimeoutOrNull(BORROW_POSTER_BUDGET_MS) {
    outer@ for (kind in NORMAL_SOURCE_ORDER) {
      if (kind == ownKind) continue
      for (query in titles) {
        val hits = searchNormalSource(kind, query) ?: continue
        val proven = hits.firstOrNull { hit ->
          isProvenSameTitle(titles, seedYear, hit) &&
            hit.posterCandidates.any { usableRepairedPosterUrl(it) != null }
        } ?: continue
        borrowed = proven.posterCandidates
          .firstNotNullOfOrNull { usableRepairedPosterUrl(it) }
        if (borrowed != null) break@outer
      }
    }
    }
  }
  synchronized(borrowPosterCache) {
    // A hit is kept for the session; a miss only briefly, so a
    // source coming back is retried on a later open.
    val ttl = if (borrowed != null) BORROW_POSTER_HIT_TTL_MS
    else BORROW_POSTER_MISS_TTL_MS
    borrowPosterCache[animeId] = (now + ttl) to borrowed
  }
  return borrowed
}

internal const val BORROW_POSTER_HIT_TTL_MS = 6L * 60L * 60L * 1000L
internal const val BORROW_POSTER_MISS_TTL_MS = 60L * 1000L

/**
 * fix230: a normal details Success with an empty poster or
 * description is completed from the next identity-proven
 * source, sequentially (own source skipped): first the proven
 * search hit's own fields, then that hit's real details, then
 * the next source. Fields the main source did provide are
 * never overwritten, and a complete Success returns untouched
 * with zero extra requests.
 */
internal suspend fun AnimeRepositoryImpl.fillEmptyNormalDetails(
  anime: Anime,
): Anime {
  var result = anime.withRepairedPosters()
  fun needsPoster() = usableRepairedPosterUrl(result.coverImageUrl) == null
  fun needsDescription() = result.description.isNullOrBlank()
  if (!needsPoster() && !needsDescription()) return result

  val ownKind = SourceIds.kindOf(result.id)
  val titles = (result.titleCandidates + result.displayTitle)
    .filter { it.isNotBlank() }
    .distinct()
    .take(POSTER_MAX_TITLE_QUERIES)
  if (titles.isEmpty()) return result

  fun absorb(other: Anime) {
    val otherCover = usableRepairedPosterUrl(other.coverImageUrl)
      ?: other.posterAlternates
        .firstNotNullOfOrNull { usableRepairedPosterUrl(it) }
    result = result.copy(
      coverImageUrl =
        if (needsPoster()) otherCover ?: result.coverImageUrl
        else result.coverImageUrl,
      bannerImageUrl = result.bannerImageUrl
        ?: repairStoredPosterUrl(other.bannerImageUrl)
        ?: otherCover,
      posterAlternates =
        (result.posterAlternates +
          listOfNotNull(other.coverImageUrl, other.bannerImageUrl) +
          other.posterAlternates)
          .mapNotNull { usableRepairedPosterUrl(it) }
          .distinct(),
      description =
        if (needsDescription()) {
          other.description?.takeIf { it.isNotBlank() }
            ?: result.description
        } else {
          result.description
        },
    )
  }

  // Overall budget: a slow next source must not hold the
  // details page hostage; whatever was absorbed stands.
  withTimeoutOrNull(FILL_DETAILS_BUDGET_MS) {
  for (kind in NORMAL_SOURCE_ORDER) {
    if (kind == ownKind) continue
    if (!needsPoster() && !needsDescription()) break
    for (query in titles) {
      if (!needsPoster() && !needsDescription()) break
      val hits = searchNormalSource(kind, query) ?: continue
      val proven = hits.filter { hit ->
        isProvenSameTitle(titles, result.seasonYear, hit)
      }
      for (hit in proven) {
        absorb(hit)
        if (!needsPoster() && !needsDescription()) break
        // The card alone did not fill the gap: its real details
        // may carry the poster/description the card lacked.
        val details = try {
          normalDetailsForHit(hit)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
        if (details is NetworkResult.Success) absorb(details.data)
        if (!needsPoster() && !needsDescription()) break
      }
    }
  }
  }
  return result
}

// fix230: poster-borrow dispatch, split from
// AnimeRepositoryImpl for the push payload cap.
internal suspend fun AnimeRepositoryImpl.borrowPosterSequential(
  animeId: Int,
  seedTitle: String?,
  seedYear: Int?,
  // fix252: alternate known titles for the identity proof.
  seedTitles: List<String> = emptyList(),
): String? {
  // fix230: dispatch by kind (details-page only, and only
  // after a real poster failure — the caller guarantees
  // that). Sex-video keeps its 1.0.48 resolver path;
  // hentai/animation heal through the adult resolver with
  // the registry/seed title; a normal title borrows
  // sequentially from the next normal source.
  return when (SourceIds.kindOf(animeId)) {
    SourceIds.SourceKind.SEXVIDEO ->
      adultResolver?.borrowSexVideoPoster(animeId)
    SourceIds.SourceKind.HANIME,
    SourceIds.SourceKind.HENTAI_FALLBACK,
    SourceIds.SourceKind.ANIMATION -> {
      val resolver = adultResolver ?: return null
      val title =
        seedTitle?.takeIf { it.isNotBlank() }
          ?: seedTitles.firstOrNull { it.isNotBlank() }
          ?: resolver.registryCards(listOf(animeId))[animeId]
            ?.displayTitle?.takeIf { it.isNotBlank() }
          ?: legacyTitlesFor(animeId).firstOrNull()
          ?: return null
      resolver.healPoster(animeId, title)
    }
    SourceIds.SourceKind.FILMJOO,
    SourceIds.SourceKind.ANIMEX,
    SourceIds.SourceKind.BOLBOL_JAN,
    SourceIds.SourceKind.LEGACY_ANILIST ->
      borrowNormalPoster(animeId, seedTitle, seedYear, seedTitles)
    null -> null
  }
}

