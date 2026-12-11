package com.example.data.remote.comic

import com.example.data.remote.common.AdultContentBlacklist
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicTagGroup

/**
 * The comic vocabulary, built on the animation pattern
 * (AnimationVocabulary): one merged option per real tag /
 * parody / character / artist / group, every serving source
 * key retained on the option, the shared blacklist applied to
 * the whole vocabulary before anything is cached or shown,
 * fixed popular chips for instant display, and a local search
 * over the cached vocabulary (the long tail additionally comes
 * from live autocomplete suggestions).
 *
 * Before this, comics only had the genre dimension: each
 * source returned a popular-tags page and the repository
 * merged them into one flat genre list. A parody, character or
 * artist was unreachable — searching the title text was the
 * only way, and most galleries do not carry the parody name in
 * their title.
 */
object ComicVocabulary {

  fun slugify(value: String): String =
    value
      .lowercase()
      .replace(Regex("[^a-z0-9]+"), "-")
      .trim('-')

  /**
   * Label form used for identity and slug completion: e-hentai
   * namespace prefixes and 3hentai's trailing "(female)" /
   * "(male)" name the same tag the other sources list plainly,
   * so they are stripped before slugifying (the shown label
   * stays the first source's own wording).
   */
  fun cleanLabel(value: String): String {
    var label = value.trim().lowercase()
    val colon = label.indexOf(':')
    if (colon in 1..12) label = label.substring(colon + 1).trim()
    for (suffix in listOf(" (female)", " (male)")) {
      if (label.endsWith(suffix)) {
        label = label.dropLast(suffix.length).trim()
      }
    }
    return label
  }

  /** Canonical identity: group + slug, so a tag and a parody
   *  that share a label never collapse into one option. */
  fun canonicalKey(option: ComicGenreOption): String =
    option.group.name.lowercase() + ":" +
      slugify(cleanLabel(option.label)).ifBlank { slugify(option.key) }

  fun isBlocked(option: ComicGenreOption): Boolean =
    AdultContentBlacklist.isBlockedText(option.label) ||
      AdultContentBlacklist.isBlockedText(option.key) ||
      option.aliases.any { AdultContentBlacklist.isBlockedText(it) }

  /** Route segment / search namespace of a group. */
  fun namespaceOf(group: ComicTagGroup): String =
    when (group) {
      ComicTagGroup.TAG -> "tag"
      ComicTagGroup.PARODY -> "parody"
      ComicTagGroup.CHARACTER -> "character"
      ComicTagGroup.ARTIST -> "artist"
      ComicTagGroup.GROUP -> "group"
      ComicTagGroup.CATEGORY -> "category"
    }

  /**
   * Merge [incoming] into [base] by canonical key. Counts keep
   * the largest source count (summing would double-count the
   * same galleries across mirrors), aliases union, and every
   * serving slug/id is retained. Blocked items never enter the
   * merged vocabulary — the filter runs here, before caching
   * and before display, over the whole vocabulary.
   */
  fun merge(
    base: List<ComicGenreOption>,
    incoming: List<ComicGenreOption>,
  ): List<ComicGenreOption> {
    val byKey = LinkedHashMap<String, ComicGenreOption>()
    for (option in base + incoming) {
      if (option.label.isBlank()) continue
      val key = canonicalKey(option)
      if (key.endsWith(":")) continue
      val normalized = option.copy(key = key)
      if (isBlocked(normalized)) continue
      val existing = byKey[key]
      byKey[key] =
        if (existing == null) normalized else mergePair(existing, normalized)
    }
    return byKey.values.toList()
  }

  fun mergePair(
    first: ComicGenreOption,
    second: ComicGenreOption,
  ): ComicGenreOption =
    ComicGenreOption(
      key = first.key,
      label =
        when {
          first.popularRank != null -> first.label
          second.popularRank != null -> second.label
          first.label.length >= second.label.length -> first.label
          else -> second.label
        },
      nhentaiTagId = first.nhentaiTagId ?: second.nhentaiTagId,
      nhentaiTagName = first.nhentaiTagName ?: second.nhentaiTagName,
      manhwaSlug = first.manhwaSlug ?: second.manhwaSlug,
      ehentaiTag = first.ehentaiTag ?: second.ehentaiTag,
      threeHentaiSlug = first.threeHentaiSlug ?: second.threeHentaiSlug,
      hentaiFoxSlug = first.hentaiFoxSlug ?: second.hentaiFoxSlug,
      mangaDistrictSlug = first.mangaDistrictSlug ?: second.mangaDistrictSlug,
      doujinsTagId = first.doujinsTagId ?: second.doujinsTagId,
      imhentaiSlug = first.imhentaiSlug ?: second.imhentaiSlug,
      nhentaiToSlug = first.nhentaiToSlug ?: second.nhentaiToSlug,
      nhentaiXxxSlug = first.nhentaiXxxSlug ?: second.nhentaiXxxSlug,
      hentaiEraSlug = first.hentaiEraSlug ?: second.hentaiEraSlug,
      multpornSlug = first.multpornSlug ?: second.multpornSlug,
      hentaiReadSlug = first.hentaiReadSlug ?: second.hentaiReadSlug,
      threeHentaiToSlug = first.threeHentaiToSlug ?: second.threeHentaiToSlug,
      hdPornComicsSlug = first.hdPornComicsSlug ?: second.hdPornComicsSlug,
      group = first.group,
      count = maxOf(first.count, second.count),
      aliases =
        (first.aliases + second.aliases + listOf(first.label, second.label))
          .map { it.trim() }
          .filter { it.isNotBlank() }
          .distinctBy { AdultContentBlacklist.normalize(it) }
          .filter {
            AdultContentBlacklist.normalize(it) !=
              AdultContentBlacklist.normalize(first.label)
          }
          .take(12),
      popularRank =
        listOfNotNull(first.popularRank, second.popularRank).minOrNull(),
    )

  /**
   * Complete the slug fields of the sources that share the
   * standard nhentai slug vocabulary, so an option learned from
   * one source (or from autocomplete) also searches the
   * mirrors. A slug that does not exist on a mirror answers an
   * empty page there — the merge never fakes a match. Sources
   * whose slug forms differ (manhwa, mangadistrict, doujins
   * ids, multporn, hdporncomics) are deliberately not completed.
   */
  fun completeSlugs(option: ComicGenreOption): ComicGenreOption {
    val slug = slugify(cleanLabel(option.label))
    if (slug.isBlank()) return option
    val namespace = namespaceOf(option.group)
    return option.copy(
      // fix215: the completed nhentai name is the cleaned label
      // (namespace prefix / (female) suffix stripped, lowercased),
      // not the raw label — nhentai names never carry either.
      nhentaiTagName = option.nhentaiTagName ?: cleanLabel(option.label),
      ehentaiTag =
        option.ehentaiTag
          ?: when (option.group) {
            ComicTagGroup.PARODY,
            ComicTagGroup.CHARACTER,
            ComicTagGroup.ARTIST,
            ComicTagGroup.GROUP ->
              "$namespace:${option.label.trim().trimEnd('.')}"
            else -> null
          },
      threeHentaiSlug = option.threeHentaiSlug ?: slug,
      hentaiFoxSlug = option.hentaiFoxSlug ?: slug,
      imhentaiSlug = option.imhentaiSlug ?: slug,
      nhentaiToSlug = option.nhentaiToSlug ?: slug,
      nhentaiXxxSlug = option.nhentaiXxxSlug ?: slug,
      hentaiEraSlug = option.hentaiEraSlug ?: slug,
      hentaiReadSlug = option.hentaiReadSlug ?: slug,
      threeHentaiToSlug = option.threeHentaiToSlug ?: slug,
    )
  }

  /**
   * Local vocabulary search, the animation ranking: exact and
   * prefix matches first, then by real source count. fix203:
   * no artificial result cap — rendering is incremental in
   * the filter sheet, searching reaches the whole vocabulary.
   */
  fun search(
    vocabulary: List<ComicGenreOption>,
    query: String,
    limit: Int = Int.MAX_VALUE,
  ): List<ComicGenreOption> {
    val normalizedQuery = AdultContentBlacklist.normalize(query)
    if (normalizedQuery.isBlank()) {
      return vocabulary
        .sortedWith(
          compareBy<ComicGenreOption> { it.popularRank ?: Int.MAX_VALUE }
            .thenByDescending { it.count },
        )
        .take(limit)
    }
    val tokens =
      normalizedQuery
        .map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("")
        .split(' ')
        .filter { it.isNotBlank() }
    return vocabulary
      .mapNotNull { option ->
        val haystack = AdultContentBlacklist.normalize(option.searchText)
        val words =
          haystack
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotBlank() }
        // fix205: short tokens must start a word (no raw
        // substring flood), longer tokens may match inside.
        val matched =
          tokens.all { token ->
            words.any { it.startsWith(token) } ||
              (token.length >= 4 && words.any { token in it })
          }
        if (!matched) return@mapNotNull null
        val label = AdultContentBlacklist.normalize(option.label)
        val score =
          when {
            label == normalizedQuery -> 0
            label.startsWith(normalizedQuery) -> 1
            tokens.all { token ->
              words.any { it.startsWith(token) }
            } -> 2
            else -> 3
          }
        option to score
      }
      .sortedWith(
        compareBy<Pair<ComicGenreOption, Int>> { it.second }
          .thenByDescending { it.first.count }
          .thenBy { it.first.popularRank ?: Int.MAX_VALUE },
      )
      .take(limit)
      .map { it.first }
  }

  /** Popular slice of one group from the merged vocabulary. */
  fun popularOf(
    vocabulary: List<ComicGenreOption>,
    group: ComicTagGroup,
    limit: Int,
  ): List<ComicGenreOption> =
    vocabulary
      .filter { it.group == group }
      .sortedWith(
        compareBy<ComicGenreOption> { it.popularRank ?: Int.MAX_VALUE }
          .thenByDescending { it.count }
          .thenBy { it.label.lowercase() },
      )
      .take(limit)

  private fun popular(rank: Int, name: String): ComicGenreOption {
    val slug = slugify(name)
    return completeSlugs(
      ComicGenreOption(
        key = "tag:$slug",
        label = name,
        ehentaiTag = EHENTAI_POPULAR[name],
        group = ComicTagGroup.TAG,
        popularRank = rank,
      )
    )
  }

  // Namespaced forms proven in the e-hentai static vocabulary;
  // the rest stay uncompleted there rather than guessing a
  // namespace that returns no hits.
  private val EHENTAI_POPULAR =
    mapOf(
      "big breasts" to "female:big breasts",
      "sole female" to "female:sole female",
      "sole male" to "male:sole male",
      "group" to "female:group",
      "stockings" to "female:stockings",
      "schoolgirl uniform" to "female:schoolgirl uniform",
      "glasses" to "female:glasses",
      "ahegao" to "female:ahegao",
      "yaoi" to "male:yaoi",
      "dark skin" to "female:dark skin",
      "paizuri" to "female:paizuri",
      "netorare" to "female:netorare",
      "futanari" to "female:futanari",
      "twintails" to "female:twintails",
      "big penis" to "male:big penis",
      "femdom" to "female:femdom",
      "swimsuit" to "female:swimsuit",
      "impregnation" to "female:impregnation",
      "yuri" to "female:yuri",
      "kemonomimi" to "female:kemonomimi",
      "big ass" to "female:big ass",
      "maid" to "female:maid",
      "lingerie" to "female:lingerie",
      "small breasts" to "female:small breasts",
      "full color" to "other:full color",
      "uncensored" to "other:uncensored",
      "milf" to "female:milf",
      "anal" to "female:anal",
      "bondage" to "female:bondage",
      "tentacles" to "female:tentacles",
      "demon girl" to "female:demon girl",
      "elf" to "female:elf",
    )

  /**
   * The fixed popular tag chips (the most-used tags of the
   * largest catalogue, live-checked), available instantly with
   * no network exactly like the animation popular chips. The
   * blacklist filter runs over them too before display.
   * Everything else — parodies, characters, artists and the
   * long tail — comes from the cached vocabulary search and
   * live suggestions.
   */
  val popularOptions: List<ComicGenreOption> =
    listOf(
      "big breasts", "sole female", "sole male", "group", "anal",
      "stockings", "blowjob", "schoolgirl uniform", "full color",
      "glasses", "ahegao", "yaoi", "bondage", "x-ray", "milf",
      "dark skin", "paizuri", "netorare", "sex toys", "futanari",
      "double penetration", "twintails", "big penis", "ponytail",
      "femdom", "swimsuit", "impregnation", "collar", "yuri",
      "kemonomimi", "kissing", "cheating", "big ass", "pantyhose",
      "masturbation", "tentacles", "bikini", "uncensored",
      "sister", "lactation", "crossdressing", "huge breasts",
      "pregnant", "fingering", "handjob", "gloves", "teacher",
      "maid", "very long hair", "condom", "mother", "harem",
      "gender bender", "lingerie", "cunnilingus", "tail", "horns",
      "small breasts", "footjob", "piercing", "catgirl", "bald",
      "demon girl", "squirting", "gyaru", "elf", "bunny girl",
      "halo", "garter belt", "blindfold", "nakadashi", "incest",
      "mind control", "story arc", "tankoubon", "muscle",
      "rough translation", "sweating", "tomgirl", "beauty mark",
      "nurse", "witch", "angel", "monster girl", "vampire",
      "werewolf", "ghost", "robot", "alien", "fantasy",
      "schoolboy uniform", "females only", "males only",
      "multi-work series", "anthology", "full censorship",
      "mosaic censorship",
    ).mapIndexed { index, name -> popular(index + 1, name) }
      .filter { !isBlocked(it) }
}
