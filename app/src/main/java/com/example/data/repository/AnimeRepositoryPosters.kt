package com.example.data.repository

import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.BolbolJanClient
import com.example.data.remote.streaming.normalizePosterUrl
import com.example.data.remote.streaming.usablePosterUrl
import com.example.domain.model.Anime

// fix218: poster helpers split from AnimeRepositoryImpl for the push
// payload cap (same pattern as AnimeRepositorySearchGenres). The
// Bolbol index thumb was parsed but never put on search cards, and
// mergeSearchHits dropped a duplicate hit's poster, so Bolbol-only
// hits and posterless kept cards rendered black.

/** Normalized Bolbol index thumb (relative -> absolute, placeholder rejected). */
internal fun bolbolPosterUrl(raw: String?): String? =
  normalizePosterUrl(raw, BolbolJanClient.BOLBOL_BASE)

/** Normalized Animex poster/backdrop URL. */
internal fun animexPosterUrl(raw: String?): String? =
  normalizePosterUrl(raw, AnimexApiClient.ANIMEX_BASE)

/**
 * fix218: merge a duplicate search hit into the kept card — synonyms
 * (precomputed by the caller), genres union, and poster borrow: a
 * kept card whose cover/banner is missing or unusable (blank,
 * relative, data:/placeholder) takes the duplicate's usable one, so
 * the first source's posterless hit no longer blacks out the card.
 * A usable kept poster is never replaced.
 */
internal fun Anime.withDuplicateHit(
  hit: Anime,
  mergedSynonyms: List<String>,
): Anime =
  copy(
    synonyms = mergedSynonyms,
    genres = (genres + hit.genres)
      .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
    coverImageUrl =
      usablePosterUrl(coverImageUrl)
        ?: usablePosterUrl(hit.coverImageUrl)
        ?: usablePosterUrl(hit.bannerImageUrl)
        ?: coverImageUrl,
    bannerImageUrl =
      usablePosterUrl(bannerImageUrl)
        ?: usablePosterUrl(hit.bannerImageUrl)
        ?: usablePosterUrl(hit.coverImageUrl)
        ?: bannerImageUrl,
  )
