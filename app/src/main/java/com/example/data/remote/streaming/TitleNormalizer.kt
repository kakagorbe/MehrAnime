package com.example.data.remote.streaming

/**
 * 1.0.5 (group F) — search-title normalizer for the multi-source search and
 * the client-side Bolbol Jan index search.
 *
 * This is deliberately a *search* normalizer, not a second [TitleMatcher]:
 * [TitleMatcher.normalize] stays the single source of truth for script
 * normalisation (Arabic ي/ك -> Persian ی/ک, ZWNJ -> space, Persian/Arabic
 * digits -> Latin, punctuation -> space) and for season markers, and this
 * object builds on top of it. What it adds is the noise that streaming
 * sources glue onto titles:
 *
 * - leading kind prefixes: «فیلم»، «سریال»، «انیمه» and the/a/an;
 * - qualifier words anywhere in the title: «دوبله»، «فارسی»، «زیرنویس»،
 *   «چسبیده»، «بدون سانسور»، «کامل» and dubbed/subbed/hardsub/softsub;
 * - Arabic diacritics (tashkeel) and tatweel (kashida).
 *
 * Season/part/cour markers are NOT stripped — "X Season 2" and "X" must
 * stay distinguishable, exactly as [TitleMatcher] keeps them — and a
 * known-season mismatch still vetoes a fuzzy match.
 *
 * Stripping never empties a title: if every token is a prefix/qualifier,
 * the pre-strip normalised form is returned, so a query like «دوبله» on
 * its own still searches for something instead of matching everything.
 */
object TitleNormalizer {

  /** Arabic diacritics (tanwin, harakat, shadda, sukun), superscript alef and tatweel. */
  private val diacriticsRegex = Regex("[\u064B-\u0652\u0670\u0640]")

  /** Kind prefixes stripped only from the START of a title. */
  private val leadingPrefixes =
    setOf("فیلم", "سریال", "انیمه", "انیمیشن", "the", "a", "an")

  /** Qualifier words stripped ANYWHERE in a title ("بدون سانسور" = two tokens). */
  private val qualifierWords =
    setOf(
      "دوبله",
      "فارسی",
      "زیرنویس",
      "چسبیده",
      "بدون",
      "سانسور",
      "کامل",
      "dubbed",
      "subbed",
      "hardsub",
      "softsub",
    )

  /**
   * Normalizes a title for search comparison: [TitleMatcher.normalize]
   * first (script, digits, punctuation), then diacritics, then the
   * leading kind prefix and qualifier words. Lowercase, single spaces.
   */
  fun normalizeSearchText(rawTitle: String): String {
    val base = TitleMatcher.normalize(rawTitle)
    if (base.isBlank()) return ""
    val withoutDiacritics = diacriticsRegex.replace(base, "")
    val tokens =
      withoutDiacritics.split(' ').filter { it.isNotBlank() }
    if (tokens.isEmpty()) return ""
    val withoutPrefix = tokens.dropWhile { it in leadingPrefixes }
    val stripped = withoutPrefix.filter { it !in qualifierWords }
    val result = stripped.joinToString(" ").trim()
    // Never strip a title down to nothing (e.g. the query "دوبله" alone).
    return result.ifBlank { base }
  }

  /**
   * Match score between a [query] and a [title], both run through
   * [normalizeSearchText] first. 1.0 = identical, 0.9 = the title contains
   * the whole query, 0.85 = every query token (>= 2 chars) appears in the
   * title in any order; otherwise the [TitleMatcher] fuzzy similarity
   * (0.0-1.0). A known-season mismatch on both sides vetoes the fuzzy leg
   * (returns 0.0) but never vetoes an exact/contains/token match, which
   * already carries the season token inside the compared text.
   */
  fun score(query: String, title: String): Double =
    scoreNormalized(
      normalizedQuery = normalizeSearchText(query),
      normalizedTitle = normalizeSearchText(title),
      rawQuery = query,
      rawTitle = title,
    )

  /**
   * 1.0.6: [score] for already-normalized inputs — [normalizedQuery] and
   * [normalizedTitle] must be [normalizeSearchText] outputs. Same legs
   * as [score]; only the fuzzy leg still needs the raw strings, because
   * [TitleMatcher.similarity] normalizes (script-level) itself and the
   * season veto reads the raw titles. Lets a caller that precomputed the
   * normalized forms once (e.g. [BolbolJanClient] over its 39k-entry
   * index) score without re-normalizing every field on every query.
   */
  fun scoreNormalized(
    normalizedQuery: String,
    normalizedTitle: String,
    rawQuery: String,
    rawTitle: String,
  ): Double {
    if (normalizedQuery.isBlank() || normalizedTitle.isBlank()) return 0.0
    if (normalizedTitle == normalizedQuery) return 1.0
    if (normalizedTitle.contains(normalizedQuery)) return 0.9
    val queryTokens = normalizedQuery.split(' ').filter { it.length >= 2 }
    // 1.0.10: the title token set is built once, not once per query token.
    val titleTokens = normalizedTitle.split(' ').toSet()
    if (
      queryTokens.isNotEmpty() &&
        queryTokens.all { it in titleTokens }
    ) {
      return 0.85
    }
    val seasonA = TitleMatcher.extractSeasonKey(rawQuery)
    val seasonB = TitleMatcher.extractSeasonKey(rawTitle)
    if (seasonA != null && seasonB != null && seasonA != seasonB) return 0.0
    return TitleMatcher.similarity(rawQuery, rawTitle)
  }

  /**
   * 1.0.28 (Bug B): strip a trailing episode/volume number ("… 1",
   * "… 2") or season marker ("… Season 1") from a catalog title for
   * fallback *searches*. 94.5% of the Hanime catalog carries such a
   * suffix, and the fallback sites require every search term to
   * match, so the extra number yields zero candidates before the
   * 0.80 matcher ever runs. The stripped form is only a search query
   * — the episode-number and identity proofs still use the real
   * numbers. Stripping never empties a title: a blank result returns
   * the input (e.g. a title that is only a number stays as-is).
   */
  fun stripTrailingNumber(rawTitle: String): String {
    val trimmed = rawTitle.trim()
    if (trimmed.isBlank()) return trimmed
    val withoutSeason =
      Regex("\\s+Season\\s+\\d+\\s*$", RegexOption.IGNORE_CASE)
        .replace(trimmed, "")
    val stripped = Regex("\\s+\\d+\\s*$").replace(withoutSeason, "")
    return stripped.ifBlank { trimmed }
  }

  /** True when [score] reaches the streaming matchers' threshold (0.80). */
  fun matches(query: String, title: String): Boolean =
    score(query, title) >= MATCH_THRESHOLD

  /**
   * True when two titles are the same title for dedupe purposes: either
   * direction scores at the match threshold. Symmetric on purpose — a
   * source title is usually longer ("One Piece دوبله فارسی") than the
   * query/AniList title, so only checking one direction would miss it.
   */
  fun isDuplicate(firstTitle: String, secondTitle: String): Boolean =
    matches(firstTitle, secondTitle) || matches(secondTitle, firstTitle)

  private const val MATCH_THRESHOLD = 0.80

  /** fix236: relevance band of a [score] (exact/contains/tokens/fuzzy). */
  fun relevanceBucket(score: Double): Int = when {
    score >= 0.999 -> 4
    score >= 0.90 -> 3
    score >= 0.85 -> 2
    score >= 0.80 -> 1
    else -> 0
  }

  /**
   * fix236: search order for every section — relevance band
   * first, freshness inside the band, exact score next, input
   * order last (stable). A dateless card takes the median date
   * of its own band for ORDERING ONLY (never written on the
   * card), so sources that print no date are not exiled to
   * the end; a fresher dated card rises, an older one sinks,
   * a dateless one stays in the middle. No network, no field
   * is invented.
   */
  fun <T> rankByRelevanceThenFreshness(
    items: List<T>,
    score: (T) -> Double,
    dateEpochSec: (T) -> Long?,
  ): List<T> {
    if (items.size < 2) return items
    val nowSec = System.currentTimeMillis() / 1000L
    data class Row(
      val item: T,
      val bucket: Int,
      val score: Double,
      val date: Long?,
      val index: Int,
    )
    val rows = items.mapIndexed { index, item ->
      val s = score(item)
      Row(
        item, relevanceBucket(s), s,
        dateEpochSec(item)?.takeIf { it in 1..nowSec + 86_400L },
        index,
      )
    }
    val medianByBucket =
      rows.filter { it.date != null }
        .groupBy { it.bucket }
        .mapValues { (_, r) ->
          r.map { it.date!! }.sorted().let { it[it.size / 2] }
        }
    return rows.sortedWith(
      compareByDescending<Row> { it.bucket }
        .thenByDescending {
          it.date ?: medianByBucket[it.bucket] ?: Long.MIN_VALUE
        }
        .thenByDescending { it.score }
        .thenBy { it.index },
    ).map { it.item }
  }
}
