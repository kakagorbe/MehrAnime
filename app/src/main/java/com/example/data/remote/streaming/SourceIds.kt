package com.example.data.remote.streaming

/**
 * 1.0.10: the source id scheme (DESIGN.md §1). All source items carry
 * NEGATIVE domain ids, so they can never collide with legacy AniList
 * ids (positive, kept only for old watchlist/history rows — see
 * [kindOf]).
 *
 * Ranges are disjoint and decodable from the id alone — no extra column
 * is needed to know where an id came from:
 * - Animex: plain negation (kept from 1.0.9, so any 1.0.9 fallback rows
 *   stay valid): domain id -N is Animex item N.
 * - Filmjoo: -(1_000_000 + mediaId).
 * - Bolbol Jan: -(2_000_000 + postId).
 * - Hanime: -(3_000_000 + hanimeId).
 * - Sex-video (1.0.35): -(4_000_000 + hash) where hash is a stable
 *   hash of `source|rawId` modulo 5_999_999 — the sex-video sources
 *   carry STRING ids (Pornhub viewkeys, Eporner ids, XVideos slugs),
 *   so no numeric inversion exists. The id alone only proves the
 *   KIND (sex-video); the video itself comes from the
 *   [com.example.data.remote.adult.SexVideoResolver] registry
 *   (memory + disk) or, as a fallback, the episode's stored page URL.
 *   The range is 6M wide (-4_000_000..-9_999_999) to keep hash
 *   collisions rare; the resolver nudges on collision.
 * - Hentai fallback (1.0.59): -(10_000_000 + hash) where hash is a
 *   stable hash of `source|pageUrl` modulo 5_999_999 — a hentai title
 *   found only on a fallback source (WatchHentai / HentaiMama /
 *   HStream / Hentaigasm / HentaiPlay / Oppai) has no Hanime catalog
 *   id, so it mints one here. The id alone only proves the KIND
 *   (hentai fallback); the episode itself comes from the
 *   [com.example.data.remote.adult.AdultResolver] fallback registry
 *   (memory + disk), exactly like the sex-video registry. The range
 *   is 6M wide (-10_000_000..-15_999_999) to keep hash collisions
 *   rare; the resolver nudges on collision.
 *
 * Note the deliberate gap at -1_000_000: it belongs to no range (a
 * Filmjoo mediaId of 0 never occurs), so [kindOf] returns null for it.
 */
object SourceIds {
  const val FILMJOO_BASE = 1_000_000
  const val BOLBOL_BASE = 2_000_000
  const val HANIME_BASE = 3_000_000
  const val SEXVIDEO_BASE = 4_000_000
  const val SEXVIDEO_RANGE = 5_999_999
  const val HENTAI_FALLBACK_BASE = 10_000_000
  const val HENTAI_FALLBACK_RANGE = 5_999_999
  // Animation has its own range so its history/library rows
  // never mix into hentai. Old animation rows minted in the
  // hentai-fallback range keep opening through that range.
  const val ANIMATION_BASE = 16_000_000
  const val ANIMATION_RANGE = 5_999_999

  fun filmjooDomainId(mediaId: Int): Int = -(FILMJOO_BASE + mediaId)

  fun bolbolDomainId(postId: Int): Int = -(BOLBOL_BASE + postId)

  fun animexDomainId(animexId: Int): Int = -animexId

  fun hanimeDomainId(hanimeId: Int): Int = -(HANIME_BASE + hanimeId)

  /**
   * 1.0.35: stable domain id for one sex video. The hash is
   * [String.hashCode] of `source|rawId` — specified and stable across
   * runs — masked to non-negative and folded into the 6M-wide range.
   * Two different videos CAN collide in theory; the resolver nudges
   * on collision, so ids handed to the UI are always unique per list.
   */
  fun sexVideoDomainId(
    source: com.example.data.remote.adult.SexVideoSource,
    rawId: String,
  ): Int {
    val hash = (source.name + "|" + rawId).hashCode() and Int.MAX_VALUE
    return -(SEXVIDEO_BASE + (hash % SEXVIDEO_RANGE))
  }

  /** True when [domainId] is a sex-video id (1.0.35 range). */
  fun isSexVideoId(domainId: Int): Boolean =
    domainId in -(SEXVIDEO_BASE + SEXVIDEO_RANGE)..-SEXVIDEO_BASE

  /**
   * 1.0.59: stable domain id for one hentai fallback episode. The hash
   * is [String.hashCode] of `source|pageUrl` — specified and stable
   * across runs — masked to non-negative and folded into the 6M-wide
   * range. Two different episodes CAN collide in theory; the resolver
   * nudges on collision, so ids handed to the UI are always unique
   * per list. [key] is the episode's own page URL on its source.
   */
  fun hentaiFallbackDomainId(
    source: StreamingSource,
    key: String,
  ): Int {
    val hash = (source.name + "|" + key).hashCode() and Int.MAX_VALUE
    return -(HENTAI_FALLBACK_BASE + (hash % HENTAI_FALLBACK_RANGE))
  }

  /** True when [domainId] is a hentai fallback id (1.0.59 range). */
  fun isHentaiFallbackId(domainId: Int): Boolean =
    domainId in -(HENTAI_FALLBACK_BASE + HENTAI_FALLBACK_RANGE)..-HENTAI_FALLBACK_BASE

  fun animationDomainId(
    source: StreamingSource,
    key: String,
  ): Int {
    val hash = (source.name + "|" + key).hashCode() and Int.MAX_VALUE
    return -(ANIMATION_BASE + (hash % ANIMATION_RANGE))
  }

  fun isAnimationId(domainId: Int): Boolean =
    domainId in -(ANIMATION_BASE + ANIMATION_RANGE)..-ANIMATION_BASE

  /**
   * Collision nudge that NEVER leaves the id's own section range:
   * one step down, wrapping from the far end back to the base end.
   * The old bare `domainId--` walked a sex-video id into the
   * hentai-fallback range, a hentai id into the animation range
   * and an animation id out of every range, so kindOf() then
   * routed details/patches to another section (or nowhere).
   */
  fun nudgedId(domainId: Int, base: Int, range: Int): Int {
    val farEnd = -(base + range)
    val baseEnd = -base
    return if (domainId - 1 < farEnd) baseEnd else domainId - 1
  }

  /** Inverse of [filmjooDomainId], or null when [domainId] is not a Filmjoo id. */
  fun filmjooMediaId(domainId: Int): Int? =
    if (domainId in -1_999_999..-1_000_001) -domainId - FILMJOO_BASE else null

  /** Inverse of [bolbolDomainId], or null when [domainId] is not a Bolbol Jan id. */
  fun bolbolPostId(domainId: Int): Int? =
    if (domainId in -2_999_999..-2_000_001) -domainId - BOLBOL_BASE else null

  /** Inverse of [animexDomainId], or null when [domainId] is not an Animex id. */
  fun animexId(domainId: Int): Int? =
    if (domainId in -999_999..-1) -domainId else null

  /** Inverse of [hanimeDomainId], or null when [domainId] is not a Hanime id. */
  fun hanimeId(domainId: Int): Int? =
    if (domainId in -3_999_999..-3_000_001) -domainId - HANIME_BASE else null

  enum class SourceKind {
    FILMJOO,
    BOLBOL_JAN,
    ANIMEX,
    HANIME,
    SEXVIDEO,
    // 1.0.59: a hentai title found only on a fallback source (no
    // Hanime catalog id). Adult, like HANIME — every HANIME guard in
    // the app lists this kind next to it.
    HENTAI_FALLBACK,
    ANIMATION,
    LEGACY_ANILIST,
  }

  /**
   * Which source a domain id belongs to. Positive ids are legacy AniList
   * ids (old watchlist/history rows); 0 and ids outside every range
   * (e.g. -1_000_000) return null — unknown, never guessed.
   */
  fun kindOf(domainId: Int): SourceKind? =
    when {
      domainId > 0 -> SourceKind.LEGACY_ANILIST
      filmjooMediaId(domainId) != null -> SourceKind.FILMJOO
      bolbolPostId(domainId) != null -> SourceKind.BOLBOL_JAN
      hanimeId(domainId) != null -> SourceKind.HANIME
      isSexVideoId(domainId) -> SourceKind.SEXVIDEO
      isHentaiFallbackId(domainId) -> SourceKind.HENTAI_FALLBACK
      isAnimationId(domainId) -> SourceKind.ANIMATION
      animexId(domainId) != null -> SourceKind.ANIMEX
      else -> null
    }
}
