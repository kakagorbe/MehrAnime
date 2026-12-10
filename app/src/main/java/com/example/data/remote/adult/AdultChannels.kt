package com.example.data.remote.adult

import com.example.data.remote.common.AdultContentBlacklist

/**
 * Channel / creator filter option (fix199 work8).
 *
 * One option is one real channel, studio, network, model or
 * brand on ONE source. The [key] carries the routing so a
 * selection can be applied without re-fetching the vocabulary:
 *  - "BRAND:<name>" — a Hanime brand (hentai tab, exact
 *    client-side filter over the catalog's own brand field).
 *  - "SEX:<SOURCE>:<kind>:<slug>" — a sex-video channel
 *    (kind = channel / network / pornstar, whichever the
 *    source really publishes).
 *  - "ANIM:<SOURCE>:model:<slug>" — an animation creator
 *    (rule34video / rule34.tube models), or a sex-video
 *    channel reused on the animation tab
 *    ("ANIM:XHAMSTER:channel:<slug>" etc.).
 *
 * [sourceLabel] is the real site name and is shown ONLY inside
 * the filter sheet (same standing rule as the source picker);
 * active chips outside the sheet show [label] alone.
 *
 * The shared blacklist is applied to every channel name and
 * slug before an option is cached or shown — a blocked name
 * never reaches the filter, exactly like animation/comic
 * vocabulary options.
 */
data class AdultChannelOption(
  val key: String,
  val label: String,
  val sourceLabel: String,
  val count: Int? = null,
) {
  val slug: String
    get() = key.substringAfterLast(':')

  val kind: String
    get() = key.split(':').getOrNull(2).orEmpty()

  /** Sex-video source of a SEX:/ANIM: option, else null. */
  val sexVideoSource: SexVideoSource?
    get() =
      key.split(':').getOrNull(1)?.let { name ->
        SexVideoSource.entries.firstOrNull { it.name == name }
      }
}

object AdultChannels {

  fun brandOption(name: String, count: Int): AdultChannelOption =
    AdultChannelOption(
      key = "BRAND:$name",
      label = name,
      sourceLabel = "Hanime",
      count = count,
    )

  /** Oppai studio (hentai tab, merged with Hanime brands). */
  fun studioOption(name: String): AdultChannelOption =
    AdultChannelOption(
      key = "STUDIO:OPPAI:$name",
      label = name,
      sourceLabel = "Oppai",
    )

  /** "Little Pony Wife" -> "little-pony-wife" (slug guess). */
  fun slugify(value: String): String =
    value
      .lowercase()
      .replace(Regex("[^a-z0-9]+"), "-")
      .trim('-')

  /**
   * Merge [incoming] into [base] by key; the base sample wins
   * (a cached index entry keeps its real label/count over a
   * live suggestion of the same channel). Blocked options
   * never survive the merge.
   */
  fun merge(
    base: List<AdultChannelOption>,
    incoming: List<AdultChannelOption>,
  ): List<AdultChannelOption> = clean(base + incoming)

  /** Words of a name/query: separators fold to spaces. */
  fun searchWords(text: String): List<String> =
    text.lowercase()
      .map { if (it.isLetterOrDigit()) it else ' ' }
      .joinToString("")
      .split(' ')
      .filter { it.isNotBlank() }

  /**
   * One token against a name's words. Short tokens must start
   * a word ("ntr" must not match country/entry/control);
   * longer tokens may also match inside a word, so partial
   * long names stay findable.
   */
  fun tokenMatches(token: String, words: List<String>): Boolean =
    words.any { it.startsWith(token) } ||
      (token.length >= 4 && words.any { token in it })

  /**
   * Ranked local search over a channel vocabulary, no result
   * cap. fix205: matching is word-prefix based (raw substring
   * flooded the sheet with unrelated names from the ~25k
   * cached vocabulary), the site name is not searchable text
   * (typing a site name returned its whole index), and live
   * suggestions rank ahead of equal cached matches so a typed
   * exact name is never buried behind the cache. A blank
   * query returns the vocabulary unchanged.
   */
  fun search(
    options: List<AdultChannelOption>,
    query: String,
    liveKeys: Set<String> = emptySet(),
  ): List<AdultChannelOption> {
    val tokens = searchWords(query)
    if (tokens.isEmpty()) return options
    val normalized = tokens.joinToString(" ")
    val slugForm = tokens.joinToString("-")
    return options
      .mapIndexedNotNull { index, option ->
        val words =
          searchWords(option.label) + searchWords(option.slug)
        if (!tokens.all { tokenMatches(it, words) }) {
          return@mapIndexedNotNull null
        }
        val label = searchWords(option.label).joinToString(" ")
        val score =
          when {
            label == normalized ||
              option.slug.lowercase() == slugForm -> 0
            label.startsWith(normalized) -> 1
            tokens.all { token ->
              words.any { it.startsWith(token) }
            } -> 2
            else -> 3
          }
        val liveRank = if (option.key in liveKeys) 0 else 1
        // Section-native creators (rule34 models, Hanime
        // brands, Oppai studios) ahead of cross-section
        // names at equal score.
        val nativeRank =
          if (option.key.startsWith("ANIM:RULE34") ||
            option.key.startsWith("BRAND:") ||
            option.key.startsWith("STUDIO:")
          ) {
            0
          } else {
            1
          }
        RankedChannel(
          score, liveRank, nativeRank,
          -(option.count ?: -1), index, option,
        )
      }
      .sortedWith(
        compareBy(
          { it.score }, { it.liveRank }, { it.nativeRank },
          { it.negCount }, { it.index },
        )
      )
      .map { it.option }
  }

  private data class RankedChannel(
    val score: Int,
    val liveRank: Int,
    val nativeRank: Int,
    val negCount: Int,
    val index: Int,
    val option: AdultChannelOption,
  )

  fun sexOption(
    source: SexVideoSource,
    kind: String,
    slug: String,
    label: String,
    sourceLabel: String,
  ): AdultChannelOption =
    AdultChannelOption(
      key = "SEX:${source.name}:$kind:$slug",
      label = label,
      sourceLabel = sourceLabel,
    )

  fun animationOption(
    sourceName: String,
    kind: String,
    slug: String,
    label: String,
    sourceLabel: String,
  ): AdultChannelOption =
    AdultChannelOption(
      key = "ANIM:$sourceName:$kind:$slug",
      label = label,
      sourceLabel = sourceLabel,
    )

  fun isBlocked(option: AdultChannelOption): Boolean =
    AdultContentBlacklist.isBlockedText(option.label) ||
      AdultContentBlacklist.isBlockedText(option.slug.replace('-', ' '))

  /** Drop blocked/blank/duplicate options, keep source order. */
  fun clean(options: List<AdultChannelOption>): List<AdultChannelOption> =
    options
      .filter { it.label.isNotBlank() && it.slug.isNotBlank() }
      .filter { !isBlocked(it) }
      .distinctBy { it.key }

  /** "21-sextury-videos" -> "21 Sextury Videos" (fallback label). */
  fun prettifySlug(slug: String): String =
    slug
      .replace('-', ' ')
      .replace('_', ' ')
      .split(' ')
      .filter { it.isNotBlank() }
      .joinToString(" ") { word ->
        word.replaceFirstChar { it.uppercaseChar() }
      }
      .ifBlank { slug }

  /** Strip markup/entities a scraped index link may carry. */
  fun cleanLabel(raw: String): String =
    raw
      .replace(Regex("<[^>]*>"), " ")
      .replace("&amp;", "&")
      .replace("&#39;", "'")
      .replace("&quot;", "\"")
      .replace(Regex("[#]\\d+"), " ")
      .replace(Regex("[ ]+"), " ")
      // Index cards append rank/count noise to the name
      // ("PUBA Rank 82 Videos ...", "1 Jackerman 87%").
      .substringBefore(" Rank ")
      .replace(Regex("^[0-9]+ "), "")
      .replace(Regex(" [0-9]+%$"), "")
      .replace(Regex(" [0-9.]+[KM] [0-9]+%$"), "")
      .trim()
      .trim('-', '·', '|')
      .trim()
}

/**
 * Session cache for channel vocabularies, same family as the
 * animation vocabulary cache: one parallel index fetch per
 * section, then the filter search runs locally over the cached
 * list. A failed/empty fetch is never cached, so reopening the
 * sheet retries instead of showing an empty group forever.
 */
object AdultChannelVocabularyCache {
  private const val TTL_MS = 6L * 60L * 60L * 1000L
  private val entries =
    HashMap<String, Pair<Long, List<AdultChannelOption>>>()
  // fix203: background-grown index pages, kept apart from the
  // base vocabulary so a base refresh never loses the grown
  // tail and live suggestions never pollute either cache.
  private val extended =
    HashMap<String, List<AdultChannelOption>>()

  @Synchronized
  fun get(section: String): List<AdultChannelOption>? {
    val entry = entries[section]
    if (entry != null &&
      System.currentTimeMillis() - entry.first >= TTL_MS
    ) {
      entries.remove(section)
    }
    val base = entries[section]?.second
    val grown = extended[section]
    return when {
      base != null && grown != null ->
        AdultChannels.merge(base, grown)
      base != null -> base
      else -> grown
    }
  }

  @Synchronized
  fun put(section: String, options: List<AdultChannelOption>) {
    if (options.isNotEmpty()) {
      entries[section] = System.currentTimeMillis() to options
    }
  }

  /** Fold one background index page into the grown tail. */
  @Synchronized
  fun addExtended(
    section: String,
    options: List<AdultChannelOption>,
  ) {
    if (options.isEmpty()) return
    extended[section] =
      AdultChannels.merge(extended[section].orEmpty(), options)
  }
}
