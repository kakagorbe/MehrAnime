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

  /**
   * fix208: a pasted profile/channel URL in the channel
   * search means its last path segment (the slug) — pasting
   * "https://www.pornhub.com/model/ntr-anime" searches
   * "ntr-anime", not the whole link. Null when the text is
   * not URL-shaped; "" for a bare domain with no slug.
   */
  fun pastedUrlSlug(query: String): String? {
    val q = query.trim()
    val noScheme =
      when {
        "://" in q -> q.substringAfter("://")
        q.startsWith("www.", ignoreCase = true) -> q
        '/' in q && '.' in q.substringBefore('/') -> q
        else -> return null
      }
    val path =
      noScheme.substringBefore('?').substringBefore('#')
        .trimEnd('/')
    if ('/' !in path) return ""
    return path.substringAfterLast('/')
      .removeSuffix(".html").removeSuffix(".htm")
      .trim()
  }

  /**
   * fix208: the query the channel search actually runs —
   * a pasted URL collapses to its slug, and a punctuation-
   * only query (no letter/digit token) behaves like blank
   * instead of firing live suggestions for "!!!".
   */
  fun effectiveChannelQuery(query: String): String {
    // fix209: Persian keyboard text transliterates to the
    // Latin name the sources publish ("انیمه" -> "anime",
    // "ntr انیمه" -> "ntr anime"); the typed text itself
    // stays visible in the sheet, only the search runs on
    // the transliteration.
    val effective =
      transliterateFa(pastedUrlSlug(query) ?: query.trim())
    return if (effective.none { it.isLetterOrDigit() }) ""
    else effective
  }

  /** "Little Pony Wife" -> "little-pony-wife" (slug guess). */
  fun slugify(value: String): String =
    transliterateFa(value)
      .lowercase()
      .replace(Regex("[^a-z0-9]+"), "-")
      .trim('-')

  /**
   * fix209: Persian/Arabic script -> Latin (Finglish) primary
   * form, so a Persian keyboard reaches Latin channel/model
   * names. Ambiguous letters take their positional primary
   * (word-initial و = v, else o; word-initial ی = y, else i;
   * word-final ه = e, else h); [queryTokenVariants] expands
   * the other readings for local matching. Persian digits
   * fold to ASCII, ZWNJ becomes a space, vowel marks drop.
   * Latin text passes through unchanged.
   */
  fun transliterateFa(text: String): String {
    if (text.none { it.code in 0x0600..0x06FF }) return text
    val out = StringBuilder(text.length)
    var wordStart = true
    for (i in text.indices) {
      val c = text[i]
      val next = text.getOrNull(i + 1)
      val wordEnd = next == null || !next.isLetter()
      val mapped: String? = when (c) {
        'ا', 'آ', 'أ', 'إ', 'ٱ' -> "a"
        'ب' -> "b"
        'پ' -> "p"
        'ت', 'ط' -> "t"
        'ث', 'س', 'ص' -> "s"
        'ج' -> "j"
        'چ' -> "ch"
        'ح' -> "h"
        'خ' -> "kh"
        'د' -> "d"
        'ذ', 'ز', 'ض', 'ظ' -> "z"
        'ر' -> "r"
        'ژ' -> "zh"
        'ش' -> "sh"
        'ع' -> "a"
        'غ', 'ق' -> "gh"
        'ف' -> "f"
        'ک', 'ك' -> "k"
        'گ' -> "g"
        'ل' -> "l"
        'م' -> "m"
        'ن' -> "n"
        'و' -> if (wordStart) "v" else "o"
        'ه', 'ة', 'ۀ' -> if (wordEnd) "e" else "h"
        'ی', 'ي', 'ئ' -> if (wordStart) "y" else "i"
        'ى' -> "a"
        'ؤ' -> "o"
        'ء' -> ""
        in '۰'..'۹' -> (c.code - 0x06F0).toString()
        in '٠'..'٩' -> (c.code - 0x0660).toString()
        else -> null
      }
      when {
        c.code == 0x200C -> out.append(' ')
        mapped != null -> out.append(mapped)
        c.code in 0x064B..0x0652 || c.code == 0x0670 -> Unit
        else -> out.append(c)
      }
      wordStart = !c.isLetter()
    }
    return out.toString()
  }

  /**
   * fix209: every plausible Latin reading of one typed
   * token, primary first, capped. Persian ambiguous letters
   * expand (و = o/v/u, ی = i/y, ه = e/h, ع = a/dropped,
   * ق/غ = gh/g); a Latin token yields only itself (accent
   * folded), so Latin search behaviour is unchanged.
   */
  fun queryTokenVariants(rawToken: String): List<String> {
    val token = rawToken.lowercase()
    if (token.none { it.code in 0x0600..0x06FF }) {
      return listOf(foldAccents(token))
    }
    var variants = listOf("")
    var wordStart = true
    for (i in token.indices) {
      val c = token[i]
      val next = token.getOrNull(i + 1)
      val wordEnd = next == null || !next.isLetter()
      val options: List<String> = when (c) {
        'و' -> if (wordStart) listOf("v", "o", "u")
          else listOf("o", "u", "v")
        'ی', 'ي', 'ئ' -> if (wordStart) listOf("y", "i")
          else listOf("i", "y")
        'ه', 'ة', 'ۀ' -> if (wordEnd) listOf("e", "h")
          else listOf("h", "e")
        'ع' -> listOf("a", "")
        'غ', 'ق' -> listOf("gh", "g")
        'ؤ' -> listOf("o", "u")
        else -> listOf(transliterateFa(c.toString()))
      }
      variants = variants.flatMap { prefix ->
        options.map { prefix + it }
      }.distinct().take(16)
      wordStart = !c.isLetter()
    }
    return variants.filter { it.isNotBlank() }
      .ifEmpty { listOf(foldAccents(token)) }
  }

  /** Latin accent fold: "animé" / "Animé" both -> "anime". */
  fun foldAccents(text: String): String {
    val out = StringBuilder(text.length)
    for (c in text.lowercase()) {
      out.append(
        when (c) {
          'à', 'á', 'â', 'ã', 'ä', 'å', 'ā' -> "a"
          'è', 'é', 'ê', 'ë', 'ē' -> "e"
          'ì', 'í', 'î', 'ï', 'ī' -> "i"
          'ò', 'ó', 'ô', 'õ', 'ö', 'ō' -> "o"
          'ù', 'ú', 'û', 'ü', 'ū' -> "u"
          'ý', 'ÿ' -> "y"
          'ñ' -> "n"
          'ç' -> "c"
          'ß' -> "ss"
          'æ' -> "ae"
          'œ' -> "oe"
          else -> c.toString()
        }
      )
    }
    return out.toString()
  }

  /**
   * fix209: adjacent-letter transpositions of a token
   * ("brazzres" -> "brazzers" is one swap). Length >= 3,
   * identical neighbours never swap (that is the token
   * itself, already a strict match).
   */
  fun transpositions(token: String): List<String> {
    if (token.length < 3) return emptyList()
    val out = ArrayList<String>(token.length - 1)
    for (i in 0 until token.length - 1) {
      if (token[i] == token[i + 1]) continue
      out += token.substring(0, i) + token[i + 1] +
        token[i] + token.substring(i + 2)
    }
    return out.distinct()
  }

  /**
   * fix209: strict [tokenMatches], or one adjacent-letter
   * transposition of the token starting a word. The fuzzy
   * form must START a word (never match inside one), the
   * same anti-flood rule fix205 set for short tokens, so a
   * typo finds its channel without unrelated names.
   */
  fun tokenMatchesFuzzy(
    token: String,
    words: List<String>,
  ): Boolean =
    tokenMatches(token, words) ||
      transpositions(token).any { swapped ->
        words.any { it.startsWith(swapped) }
      }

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

  /**
   * Words of a name/query: separators fold to spaces,
   * Persian script transliterates and Latin accents fold,
   * so both sides of a match speak the same alphabet.
   */
  fun searchWords(text: String): List<String> =
    foldAccents(transliterateFa(text.lowercase()))
      .map { if (it.isLetterOrDigit()) it else ' ' }
      .joinToString("")
      .split(' ')
      .filter { it.isNotBlank() }

  /** Raw typed tokens (script kept) for variant expansion. */
  private fun rawQueryTokens(query: String): List<String> =
    query.lowercase()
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
    // fix209: each typed token expands to its Latin
    // readings (Persian keyboard) and, separately, its
    // one-swap transpositions (typo). A token matches when
    // any reading matches strictly; exactly one token may
    // match by transposition alone, ranked below every
    // strict result, and fuzzy rows drop entirely when
    // strict results are already plentiful (no flood).
    val rawTokens = rawQueryTokens(query)
    val variantSets =
      rawTokens.map { queryTokenVariants(it) }
    if (variantSets.isEmpty()) return options
    val fuzzySets = variantSets.map { variants ->
      variants.flatMap { transpositions(it) }.distinct()
    }
    val skeletonSets = rawTokens.map { raw ->
      if (raw.none { it.code in 0x0600..0x06FF }) {
        emptySet()
      } else {
        queryTokenVariants(raw)
          .map { variant ->
            variant.filter { it !in "aeiou" }
          }
          .filter { it.length >= 3 }
          .toSet()
      }
    }
    val tokens = variantSets.map { it.first() }
    val normalized = tokens.joinToString(" ")
    val slugForm = tokens.joinToString("-")
    val ranked = options
      .mapIndexedNotNull { index, option ->
        val words =
          searchWords(option.label) + searchWords(option.slug)
        var fuzzyTokens = 0
        val matched = variantSets.indices.all { i ->
          when {
            variantSets[i].any { tokenMatches(it, words) } ->
              true
            fuzzySets[i].any { swapped ->
              words.any { it.startsWith(swapped) }
            } -> {
              fuzzyTokens++
              true
            }
            skeletonSets[i].isNotEmpty() &&
              words.any { word ->
                word.filter { it !in "aeiou" } in
                  skeletonSets[i]
              } -> {
              fuzzyTokens++
              true
            }
            else -> false
          }
        }
        if (!matched || fuzzyTokens > 1) {
          return@mapIndexedNotNull null
        }
        val label = searchWords(option.label).joinToString(" ")
        val score =
          when {
            fuzzyTokens == 1 -> 4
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
    val strictCount = ranked.count { it.score < 4 }
    val sorted = ranked
      .filter { it.score < 4 || strictCount < 20 }
      .sortedWith(
        compareBy(
          { it.score }, { it.liveRank }, { it.nativeRank },
          { it.negCount }, { it.index },
        )
      )
    // Fuzzy rows cap: a typo of a common word ("ainme")
    // keeps its 50 best-ranked relatives, not thousands.
    var fuzzyKept = 0
    return sorted.filter {
      it.score < 4 || ++fuzzyKept <= 50
    }.map { it.option }
  }

  /**
   * fix209: fold a FRESH sample list into an older one —
   * the fresh label/count wins for a known key (a renamed
   * channel shows its new name), the old order is kept,
   * new keys append. Blocked options never survive.
   */
  fun refreshMerge(
    old: List<AdultChannelOption>,
    fresh: List<AdultChannelOption>,
  ): List<AdultChannelOption> {
    val freshByKey = clean(fresh).associateBy { it.key }
    val oldKeys = old.map { it.key }.toSet()
    return clean(
      old.map { freshByKey[it.key] ?: it } +
        freshByKey.values.filter { it.key !in oldKeys }
    )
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
      AdultContentBlacklist.isBlockedText(
        option.slug.replace('-', ' ').replace('.', ' '),
      )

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
  const val TTL_MS = 6L * 60L * 60L * 1000L
  private val entries =
    HashMap<String, Pair<Long, List<AdultChannelOption>>>()
  // fix203: background-grown index pages, kept apart from the
  // base vocabulary so a base refresh never loses the grown
  // tail and live suggestions never pollute either cache.
  // fix209: the grown tail carries its own timestamp (first
  // page in) and expires on the same TTL — it used to live
  // for the whole process, so a renamed/removed channel
  // kept its stale name forever and, once the base expired,
  // the tail alone answered get() and blocked the refetch
  // that would have refreshed every name.
  private val extended =
    HashMap<String, Pair<Long, List<AdultChannelOption>>>()

  private fun fresh(
    entry: Pair<Long, List<AdultChannelOption>>?,
  ): List<AdultChannelOption>? =
    entry?.takeIf {
      System.currentTimeMillis() - it.first < TTL_MS
    }?.second

  @Synchronized
  fun get(section: String): List<AdultChannelOption>? {
    if (fresh(entries[section]) == null) {
      entries.remove(section)
    }
    if (fresh(extended[section]) == null) {
      extended.remove(section)
    }
    // No fresh base = no answer: the caller refetches the
    // index (and regrows the tail), instead of serving a
    // stale tail as if it were the whole vocabulary.
    val base = entries[section]?.second ?: return null
    val grown = extended[section]?.second
    return if (grown != null) {
      AdultChannels.merge(base, grown)
    } else {
      base
    }
  }

  @Synchronized
  fun put(section: String, options: List<AdultChannelOption>) {
    if (options.isNotEmpty()) {
      entries[section] = System.currentTimeMillis() to options
    }
  }

  /**
   * Fold one background index page into the grown tail.
   * fix209: the fresh page sample wins for a known key
   * (renamed channel, new label) while the grown order is
   * kept; the TTL clock starts at the first page of a
   * growth run, so the whole tail expires together.
   */
  @Synchronized
  fun addExtended(
    section: String,
    options: List<AdultChannelOption>,
  ) {
    if (options.isEmpty()) return
    val current = extended[section]
    extended[section] =
      if (current != null && fresh(current) != null) {
        current.first to
          AdultChannels.refreshMerge(current.second, options)
      } else {
        System.currentTimeMillis() to
          AdultChannels.clean(options)
      }
  }
}
