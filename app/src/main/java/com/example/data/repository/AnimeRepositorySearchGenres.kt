package com.example.data.repository

import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.usablePosterUrl
import com.example.domain.model.Anime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

// fix215: split from AnimeRepositoryImpl for the push payload cap.
// Genre names that carry no signal (Bolbol files every title under
// these) — never used for matching; compared after normalizeGenreName.
internal val GENERIC_GENRE_NAMES = setOf("انیمه", "انیمیشن")

// fix218: posters resolved alongside genres, cached by card id so a
// repeated genre-filtered search does not refetch details.
private val searchPosterCache = LinkedHashMap<Int, String>()

// fix215: fill genres on cards carrying none usable (empty or
// generic-only), parallel, 5 s each. Animex: own details.
// Filmjoo/Bolbol: title-match an Animex hit of this search, else
// resolveAnimexGenres(keepGeneric=true) so a selected generic
// genre survives. Cached by card id; unresolved stays empty and
// the caller's AND drops it.
// fix218: cards with usable genres but no usable poster are
// enriched too, and the Animex detail/matched-hit poster that used
// to be discarded now lands on the posterless card.
internal suspend fun AnimeRepositoryImpl.enrichSearchGenres(
  cards: List<Anime>,
  animexHits: List<Anime>,
): List<Anime> = coroutineScope {
  cards.map { card ->
    async {
      val genresUsable =
        card.genres.any { normalizeGenreName(it) !in GENERIC_GENRE_NAMES }
      val posterUsable = usablePosterUrl(card.coverImageUrl) != null
      if (genresUsable && posterUsable) {
        card
      } else {
        val (resolved, poster) =
          withTimeoutOrNull(5_000L) {
            resolveSearchCardGenresAndPoster(
              card,
              animexHits,
              needGenres = !genresUsable,
              needPoster = !posterUsable,
            )
          } ?: (emptyList<String>() to null)
        if (resolved.isEmpty() && poster == null) {
          card
        } else {
          card.copy(
            genres =
              if (resolved.isEmpty()) {
                card.genres
              } else {
                (card.genres + resolved)
                  .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
              },
            coverImageUrl =
              usablePosterUrl(card.coverImageUrl) ?: poster
                ?: card.coverImageUrl,
            bannerImageUrl =
              usablePosterUrl(card.bannerImageUrl) ?: poster
                ?: card.bannerImageUrl,
          )
        }
      }
    }
  }.awaitAll()
}

private suspend fun AnimeRepositoryImpl.resolveSearchCardGenresAndPoster(
  card: Anime,
  animexHits: List<Anime>,
  needGenres: Boolean,
  needPoster: Boolean,
): Pair<List<String>, String?> {
  val cachedGenres =
    synchronized(browsePageCacheLock) { searchGenreCache[card.id] }
  val cachedPoster =
    synchronized(searchPosterCache) { searchPosterCache[card.id] }
  if ((!needGenres || cachedGenres != null) &&
    (!needPoster || cachedPoster != null)
  ) {
    return (cachedGenres ?: emptyList()) to cachedPoster
  }
  val client = animexApiClient
    ?: return (cachedGenres ?: emptyList()) to cachedPoster
  val matchedHit =
    if (SourceIds.kindOf(card.id) == SourceIds.SourceKind.ANIMEX) {
      null
    } else {
      animexHits.firstOrNull { hit ->
        hit.titleCandidates.any { hitTitle ->
          card.titleCandidates.any { TitleNormalizer.isDuplicate(hitTitle, it) }
        }
      }
    }
  val animexId =
    if (SourceIds.kindOf(card.id) == SourceIds.SourceKind.ANIMEX) {
      SourceIds.animexId(card.id)
    } else {
      matchedHit?.let { SourceIds.animexId(it.id) }
    }
  // fix218: a matched Animex hit's own poster needs no detail fetch.
  var poster =
    cachedPoster
      ?: usablePosterUrl(matchedHit?.coverImageUrl)
      ?: usablePosterUrl(matchedHit?.bannerImageUrl)
  var resolved = cachedGenres ?: emptyList()
  try {
    val detailId =
      animexId?.takeIf {
        (needGenres && cachedGenres == null) ||
          (needPoster && poster == null)
      }
    if (detailId != null) {
      when (val details = client.fetchItemDetails(detailId)) {
        is NetworkResult.Success -> {
          if (cachedGenres == null) {
            resolved =
              details.data.genres.map { it.trim() }
                .filter { it.isNotBlank() }.distinct()
          }
          // fix218: keep the detail poster/backdrop, not just genres.
          poster =
            poster
              ?: animexPosterUrl(details.data.poster)
              ?: animexPosterUrl(details.data.backdrop)
        }
        is NetworkResult.Error -> Unit
      }
    } else if (animexId == null && needGenres && cachedGenres == null) {
      resolved = resolveAnimexGenres(card, keepGeneric = true)
    }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    // Keep whatever was already resolved/cached; caller degrades.
  }
  if (resolved.isNotEmpty() && cachedGenres == null) {
    synchronized(browsePageCacheLock) {
      if (searchGenreCache.size >= 256) searchGenreCache.clear()
      searchGenreCache[card.id] = resolved
    }
  }
  if (cachedPoster == null) {
    poster?.let { resolvedPoster ->
      synchronized(searchPosterCache) {
        if (searchPosterCache.size >= 256) searchPosterCache.clear()
        searchPosterCache[card.id] = resolvedPoster
      }
    }
  }
  return resolved to poster
}
