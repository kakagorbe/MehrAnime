package com.example.data.repository

import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.TitleNormalizer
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

// fix215: fill genres on cards carrying none usable (empty or
// generic-only), parallel, 5 s each. Animex: own details.
// Filmjoo/Bolbol: title-match an Animex hit of this search, else
// resolveAnimexGenres(keepGeneric=true) so a selected generic
// genre survives. Cached by card id; unresolved stays empty and
// the caller's AND drops it.
internal suspend fun AnimeRepositoryImpl.enrichSearchGenres(
  cards: List<Anime>,
  animexHits: List<Anime>,
): List<Anime> = coroutineScope {
  cards.map { card ->
    async {
      if (card.genres.any { normalizeGenreName(it) !in GENERIC_GENRE_NAMES }) {
        card
      } else {
        val resolved =
          withTimeoutOrNull(5_000L) { resolveSearchCardGenres(card, animexHits) }
            .orEmpty()
        if (resolved.isEmpty()) card
        else card.copy(
          genres = (card.genres + resolved)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
      }
    }
  }.awaitAll()
}

private suspend fun AnimeRepositoryImpl.resolveSearchCardGenres(
  card: Anime,
  animexHits: List<Anime>,
): List<String> {
  synchronized(browsePageCacheLock) {
    searchGenreCache[card.id]?.let { return it }
  }
  val client = animexApiClient ?: return emptyList()
  val animexId =
    if (SourceIds.kindOf(card.id) == SourceIds.SourceKind.ANIMEX) {
      SourceIds.animexId(card.id)
    } else {
      animexHits.firstOrNull { hit ->
        hit.titleCandidates.any { hitTitle ->
          card.titleCandidates.any { TitleNormalizer.isDuplicate(hitTitle, it) }
        }
      }?.let { SourceIds.animexId(it.id) }
    }
  val resolved =
    try {
      if (animexId != null) {
        when (val details = client.fetchItemDetails(animexId)) {
          is NetworkResult.Success ->
            details.data.genres.map { it.trim() }
              .filter { it.isNotBlank() }.distinct()
          is NetworkResult.Error -> emptyList()
        }
      } else {
        resolveAnimexGenres(card, keepGeneric = true)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  if (resolved.isNotEmpty()) {
    synchronized(browsePageCacheLock) {
      if (searchGenreCache.size >= 256) searchGenreCache.clear()
      searchGenreCache[card.id] = resolved
    }
  }
  return resolved
}

