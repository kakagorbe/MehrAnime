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

  @Synchronized
  fun get(section: String): List<AdultChannelOption>? {
    val entry = entries[section] ?: return null
    if (System.currentTimeMillis() - entry.first >= TTL_MS) {
      entries.remove(section)
      return null
    }
    return entry.second
  }

  @Synchronized
  fun put(section: String, options: List<AdultChannelOption>) {
    if (options.isNotEmpty()) {
      entries[section] = System.currentTimeMillis() to options
    }
  }
}
