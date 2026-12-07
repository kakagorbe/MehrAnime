package com.example.data.remote.adult

import com.example.data.remote.common.AdultContentBlacklist

/** Groups shown as separate trigger filters in Animation search. */
enum class AnimationVocabularyGroup {
  STYLE,
  CONTENT,
  THEME,
  CHARACTER,
  FRANCHISE,
  OTHER,
}

/**
 * One merged Animation vocabulary item. [key] is the canonical
 * slug; every source-specific slug/id that can serve the item is
 * retained, so a multi-select only calls sources that can prove
 * the intersection. Source names never reach the UI.
 */
data class AnimationVocabularyOption(
  val key: String,
  val label: String,
  val group: AnimationVocabularyGroup = AnimationVocabularyGroup.OTHER,
  val count: Long = 0L,
  val aliases: List<String> = emptyList(),
  val popularRank: Int? = null,
  val rule34VideoSlug: String? = null,
  val rule34VideoIsCategory: Boolean = false,
  val rule34TubeSlug: String? = null,
  val rule34TubeIsCategory: Boolean = false,
  val epornerCategorySlug: String? = null,
  val porn3dxTagId: Long? = null,
  val porn3dxSlug: String? = null,
  val hentaigasmGenreSlug: String? = null,
  val watchHentaiGenreSlug: String? = null,
  val hentaiMamaGenreSlug: String? = null,
) {
  val searchText: String
    get() =
      (listOf(label, key) + aliases).joinToString(" ")

  /** Every label/slug form that can prove this item in detail tags. */
  val proofForms: List<String>
    get() =
      (
        listOf(label, key) + aliases +
          listOfNotNull(
            rule34VideoSlug,
            rule34TubeSlug,
            epornerCategorySlug,
            porn3dxSlug,
            hentaigasmGenreSlug,
            watchHentaiGenreSlug,
            hentaiMamaGenreSlug,
          )
        ).distinct()
}

/**
 * Canonical slug, synonym folding and vocabulary merging.
 * Only true synonyms collapse into one item; related genres stay
 * separate and merely find each other through aliases.
 */
object AnimationVocabulary {
  private val canonicalBySlug =
    mapOf(
      "source-filmmaker" to "sfm",
      "big-breasts" to "big-tits",
      "titjob" to "titfuck",
      "paizuri" to "titfuck",
      "titty-fuck" to "titfuck",
      "futa" to "futanari",
      "lesbians" to "lesbian",
      "cowgirl-position" to "cowgirl",
      "missionary-position" to "missionary",
      "deep-throat" to "deepthroat",
      "big-dick" to "big-penis",
      "big-cock" to "big-penis",
      "large-penis" to "big-penis",
      "daz3d" to "daz-studio",
      "vam" to "virt-a-mate",
      "comics" to "comic",
      "in-english" to "english-subtitles",
      "3d-porn" to "3d",
      "3d-animation" to "3d",
      "2d-animation" to "2d",
      "animated" to "animation",
      "hentai-game" to "game-parody",
      "porn-games" to "game-parody",
      "game-animation" to "game-parody",
      "ai" to "ai-generated",
      "ai-generated-porn" to "ai-generated",
      "thick-thighs" to "big-thighs",
      "cum-inside" to "creampie",
      "oral-sex" to "oral",
      "sex-from-behind" to "doggy-style",
      "doggystyle" to "doggy-style",
      "outdoors" to "outdoor",
      "outdoor-sex" to "outdoor",
    )

  fun slugify(value: String): String =
    value
      .lowercase()
      .replace(Regex("[^a-z0-9]+"), "-")
      .trim('-')

  fun canonicalKey(value: String): String {
    val slug = slugify(value)
    return canonicalBySlug[slug] ?: slug
  }

  fun isBlocked(option: AnimationVocabularyOption): Boolean =
    AdultContentBlacklist.isBlockedText(option.label) ||
      AdultContentBlacklist.isBlockedText(option.key) ||
      option.aliases.any { AdultContentBlacklist.isBlockedText(it) }

  /**
   * Merge [incoming] into [base] by canonical key. Counts keep
   * the largest source count (summing would double-count the
   * same videos), aliases union, and every serving slug/id is
   * retained. Blocked items never enter the merged vocabulary.
   */
  fun merge(
    base: List<AnimationVocabularyOption>,
    incoming: List<AnimationVocabularyOption>,
  ): List<AnimationVocabularyOption> {
    val byKey = LinkedHashMap<String, AnimationVocabularyOption>()
    for (option in base + incoming) {
      val key = canonicalKey(option.key.ifBlank { option.label })
      if (key.isBlank()) continue
      val normalized = option.copy(key = key)
      if (isBlocked(normalized)) continue
      val existing = byKey[key]
      byKey[key] =
        if (existing == null) {
          normalized
        } else {
          mergePair(existing, normalized)
        }
    }
    return byKey.values.toList()
  }

  fun mergePair(
    first: AnimationVocabularyOption,
    second: AnimationVocabularyOption,
  ): AnimationVocabularyOption {
    return AnimationVocabularyOption(
      key = first.key,
      label =
        when {
          first.popularRank != null -> first.label
          second.popularRank != null -> second.label
          first.label.length >= second.label.length -> first.label
          else -> second.label
        },
      group =
        when {
          first.popularRank != null -> first.group
          second.popularRank != null -> second.group
          first.group != AnimationVocabularyGroup.OTHER -> first.group
          else -> second.group
        },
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
      rule34VideoSlug = first.rule34VideoSlug ?: second.rule34VideoSlug,
      rule34VideoIsCategory =
        if (first.rule34VideoSlug != null) {
          first.rule34VideoIsCategory
        } else {
          second.rule34VideoIsCategory
        },
      rule34TubeSlug = first.rule34TubeSlug ?: second.rule34TubeSlug,
      rule34TubeIsCategory =
        if (first.rule34TubeSlug != null) {
          first.rule34TubeIsCategory
        } else {
          second.rule34TubeIsCategory
        },
      epornerCategorySlug =
        first.epornerCategorySlug ?: second.epornerCategorySlug,
      porn3dxTagId = first.porn3dxTagId ?: second.porn3dxTagId,
      porn3dxSlug = first.porn3dxSlug ?: second.porn3dxSlug,
      hentaigasmGenreSlug =
        first.hentaigasmGenreSlug ?: second.hentaigasmGenreSlug,
      watchHentaiGenreSlug =
        first.watchHentaiGenreSlug ?: second.watchHentaiGenreSlug,
      hentaiMamaGenreSlug =
        first.hentaiMamaGenreSlug ?: second.hentaiMamaGenreSlug,
    )
  }

  /**
   * Local vocabulary search: exact/prefix matches first, then
   * by real source count. At most [limit] chips ever reach the
   * filter sheet, however large the cached vocabulary is.
   */
  fun search(
    vocabulary: List<AnimationVocabularyOption>,
    query: String,
    limit: Int = 80,
  ): List<AnimationVocabularyOption> {
    val normalizedQuery = AdultContentBlacklist.normalize(query)
    if (normalizedQuery.isBlank()) {
      return vocabulary
        .sortedWith(
          compareBy<AnimationVocabularyOption> {
            it.popularRank ?: Int.MAX_VALUE
          }.thenByDescending { it.count },
        )
        .take(limit)
    }
    val tokens = normalizedQuery.split(' ').filter { it.isNotBlank() }
    return vocabulary
      .mapNotNull { option ->
        val haystack =
          AdultContentBlacklist.normalize(option.searchText)
        if (!tokens.all { it in haystack }) return@mapNotNull null
        val label = AdultContentBlacklist.normalize(option.label)
        val key = AdultContentBlacklist.normalize(option.key)
        val score =
          when {
            label == normalizedQuery || key == normalizedQuery -> 0
            label.startsWith(normalizedQuery) ||
              key.startsWith(normalizedQuery) -> 1
            tokens.all { token ->
              haystack.split(' ').any { it.startsWith(token) }
            } -> 2
            else -> 3
          }
        option to score
      }
      .sortedWith(
        compareBy<Pair<AnimationVocabularyOption, Int>> { it.second }
          .thenByDescending { it.first.count }
          .thenBy { it.first.popularRank ?: Int.MAX_VALUE },
      )
      .take(limit)
      .map { it.first }
  }

  private fun popular(
    rank: Int,
    key: String,
    label: String,
    group: AnimationVocabularyGroup,
    aliases: List<String> = emptyList(),
    rule34VideoSlug: String = key,
    rule34TubeSlug: String = key,
    porn3dxSlug: String = key,
    epornerCategorySlug: String? = null,
  ): AnimationVocabularyOption =
    AnimationVocabularyOption(
      key = key,
      label = label,
      group = group,
      aliases = aliases,
      popularRank = rank,
      rule34VideoSlug = rule34VideoSlug,
      rule34TubeSlug = rule34TubeSlug,
      porn3dxSlug = porn3dxSlug,
      epornerCategorySlug = epornerCategorySlug,
    )

  /**
   * The fixed popular chips (research rounds one and two),
   * grouped style/content/theme and ordered by popularity
   * inside each group. Everything else — franchises,
   * characters and the long tail — comes from vocabulary
   * search and live suggestions.
   */
  val popularOptions: List<AnimationVocabularyOption> =
    listOf(
      // Style / format / tools.
      popular(1, "3d", "3D", AnimationVocabularyGroup.STYLE, listOf("3d animation", "3d porn")),
      popular(2, "cartoon", "Cartoon", AnimationVocabularyGroup.STYLE, listOf("cartoon sex", "cartoon movie", "adult cartoon")),
      popular(3, "ai-generated", "AI Generated", AnimationVocabularyGroup.STYLE, listOf("ai", "ai porn")),
      popular(4, "2d", "2D", AnimationVocabularyGroup.STYLE, listOf("2d animation")),
      popular(5, "mmd", "MMD", AnimationVocabularyGroup.STYLE, listOf("mikumikudance")),
      popular(6, "sfm", "SFM", AnimationVocabularyGroup.STYLE, listOf("source filmmaker"), rule34VideoSlug = "source-filmmaker", rule34TubeSlug = "source-filmmaker"),
      popular(7, "blender", "Blender", AnimationVocabularyGroup.STYLE),
      popular(8, "game-parody", "Game Parody", AnimationVocabularyGroup.STYLE, listOf("parody", "hentai game", "porn games", "game animation")),
      popular(9, "anime-hentai", "Anime Hentai", AnimationVocabularyGroup.STYLE, listOf("hentai anime")),
      popular(10, "sound", "Sound", AnimationVocabularyGroup.STYLE, listOf("with sound")),
      popular(11, "iwara", "Iwara", AnimationVocabularyGroup.STYLE),
      popular(12, "pmv", "PMV", AnimationVocabularyGroup.STYLE, listOf("porn music video")),
      popular(13, "voice-acted", "Voice Acted", AnimationVocabularyGroup.STYLE, listOf("voice acting", "voiced")),
      popular(14, "koikatsu", "Koikatsu", AnimationVocabularyGroup.STYLE),
      popular(15, "virt-a-mate", "Virt-A-Mate", AnimationVocabularyGroup.STYLE, listOf("vam")),
      popular(16, "daz-studio", "DAZ Studio", AnimationVocabularyGroup.STYLE, listOf("daz3d", "daz")),
      popular(19, "vr", "VR", AnimationVocabularyGroup.STYLE, listOf("virtual reality")),
      popular(21, "manga", "Manga", AnimationVocabularyGroup.STYLE),
      popular(22, "ecchi", "Ecchi", AnimationVocabularyGroup.STYLE),
      popular(24, "english-subtitles", "English Subtitles", AnimationVocabularyGroup.STYLE, listOf("in english", "english subbed")),
      popular(25, "uncensored", "Uncensored", AnimationVocabularyGroup.STYLE),
      popular(26, "compilation", "Compilation", AnimationVocabularyGroup.STYLE, epornerCategorySlug = "compilation"),
      // Content / acts.
      popular(101, "blowjob", "Blowjob", AnimationVocabularyGroup.CONTENT, listOf("oral", "fellatio")),
      popular(102, "anal", "Anal", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "anal"),
      popular(103, "big-tits", "Big Tits", AnimationVocabularyGroup.CONTENT, listOf("big breasts", "busty")),
      popular(104, "big-ass", "Big Ass", AnimationVocabularyGroup.CONTENT),
      popular(105, "cowgirl", "Cowgirl", AnimationVocabularyGroup.CONTENT, listOf("riding", "cowgirl position"), rule34VideoSlug = "cowgirl-position", rule34TubeSlug = "cowgirl-position"),
      popular(106, "deepthroat", "Deepthroat", AnimationVocabularyGroup.CONTENT, listOf("deep throat")),
      popular(107, "handjob", "Handjob", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "handjob"),
      popular(108, "doggy-style", "Doggy Style", AnimationVocabularyGroup.CONTENT, listOf("doggystyle", "from behind")),
      popular(109, "milf", "MILF", AnimationVocabularyGroup.CONTENT),
      popular(110, "pov", "POV", AnimationVocabularyGroup.CONTENT, listOf("male pov")),
      popular(111, "creampie", "Creampie", AnimationVocabularyGroup.CONTENT, listOf("cum inside")),
      popular(112, "gangbang", "Gangbang", AnimationVocabularyGroup.CONTENT),
      popular(113, "futanari", "Futanari", AnimationVocabularyGroup.CONTENT, listOf("futa")),
      popular(114, "missionary", "Missionary", AnimationVocabularyGroup.CONTENT, listOf("missionary position"), rule34VideoSlug = "missionary-position", rule34TubeSlug = "missionary-position"),
      popular(115, "bdsm", "BDSM", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "bdsm"),
      popular(116, "cumshot", "Cumshot", AnimationVocabularyGroup.CONTENT),
      popular(117, "lesbian", "Lesbian", AnimationVocabularyGroup.CONTENT, listOf("lesbians", "yuri")),
      popular(118, "threesome", "Threesome", AnimationVocabularyGroup.CONTENT),
      popular(119, "group-sex", "Group Sex", AnimationVocabularyGroup.CONTENT, listOf("group"), epornerCategorySlug = "group-sex"),
      popular(120, "orgasm", "Orgasm", AnimationVocabularyGroup.CONTENT),
      popular(121, "facial", "Facial", AnimationVocabularyGroup.CONTENT, listOf("cum in mouth")),
      popular(122, "tentacles", "Tentacles", AnimationVocabularyGroup.CONTENT, listOf("tentacle")),
      popular(123, "furry", "Furry", AnimationVocabularyGroup.CONTENT, listOf("anthro")),
      popular(124, "monster", "Monster", AnimationVocabularyGroup.CONTENT),
      popular(125, "femdom", "Femdom", AnimationVocabularyGroup.CONTENT),
      popular(126, "bondage", "Bondage", AnimationVocabularyGroup.CONTENT),
      popular(127, "squirting", "Squirting", AnimationVocabularyGroup.CONTENT),
      popular(128, "kissing", "Kissing", AnimationVocabularyGroup.CONTENT),
      popular(129, "orgy", "Orgy", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "orgy"),
      popular(131, "titfuck", "Titfuck", AnimationVocabularyGroup.CONTENT, listOf("paizuri", "titjob", "titty fuck"), rule34VideoSlug = "titty-fuck", rule34TubeSlug = "titty-fuck", porn3dxSlug = "titjob"),
      popular(132, "interracial", "Interracial", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "interracial"),
      popular(133, "double-penetration", "Double Penetration", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "double-penetration"),
      popular(134, "masturbation", "Masturbation", AnimationVocabularyGroup.CONTENT, listOf("solo"), epornerCategorySlug = "masturbation"),
      popular(135, "ahegao", "Ahegao", AnimationVocabularyGroup.CONTENT),
      popular(137, "footjob", "Footjob", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "footjob"),
      popular(138, "massage", "Massage", AnimationVocabularyGroup.CONTENT, epornerCategorySlug = "massage"),
      popular(139, "toys", "Toys", AnimationVocabularyGroup.CONTENT, listOf("sex toys", "dildo"), epornerCategorySlug = "toys"),
      // Theme / features.
      popular(201, "hardcore", "Hardcore", AnimationVocabularyGroup.THEME, epornerCategorySlug = "hardcore"),
      popular(202, "mature", "Mature", AnimationVocabularyGroup.THEME, epornerCategorySlug = "mature"),
      popular(203, "fantasy", "Fantasy", AnimationVocabularyGroup.THEME),
      popular(204, "blonde", "Blonde", AnimationVocabularyGroup.THEME, epornerCategorySlug = "blonde"),
      popular(205, "brunette", "Brunette", AnimationVocabularyGroup.THEME, epornerCategorySlug = "brunette"),
      popular(206, "redhead", "Redhead", AnimationVocabularyGroup.THEME, epornerCategorySlug = "redhead"),
      popular(207, "big-penis", "Big Penis", AnimationVocabularyGroup.THEME, listOf("big dick", "big cock", "large penis"), porn3dxSlug = "big-dick"),
      popular(208, "big-thighs", "Big Thighs", AnimationVocabularyGroup.THEME, listOf("thick thighs")),
      popular(209, "stockings", "Stockings", AnimationVocabularyGroup.THEME),
      popular(210, "lingerie", "Lingerie", AnimationVocabularyGroup.THEME, epornerCategorySlug = "lingerie"),
      popular(211, "glasses", "Glasses", AnimationVocabularyGroup.THEME),
      popular(212, "uniform", "Uniform", AnimationVocabularyGroup.THEME, epornerCategorySlug = "uniform"),
      popular(213, "maid", "Maid", AnimationVocabularyGroup.THEME),
      popular(214, "bikini", "Bikini", AnimationVocabularyGroup.THEME, epornerCategorySlug = "bikini"),
      popular(215, "bbw", "BBW", AnimationVocabularyGroup.THEME, epornerCategorySlug = "bbw"),
      popular(216, "small-tits", "Small Tits", AnimationVocabularyGroup.THEME, epornerCategorySlug = "small-tits"),
      popular(217, "giantess", "Giantess", AnimationVocabularyGroup.THEME),
      popular(218, "elf", "Elf", AnimationVocabularyGroup.THEME),
      popular(219, "demon", "Demon", AnimationVocabularyGroup.THEME, listOf("succubus")),
      popular(220, "succubus", "Succubus", AnimationVocabularyGroup.THEME),
      popular(221, "orc", "Orc", AnimationVocabularyGroup.THEME),
      popular(222, "robot", "Robot", AnimationVocabularyGroup.THEME),
      popular(223, "bunny-girl", "Bunny Girl", AnimationVocabularyGroup.THEME),
      popular(224, "cosplay", "Cosplay", AnimationVocabularyGroup.THEME),
      popular(225, "roleplay", "Roleplay", AnimationVocabularyGroup.THEME),
      popular(226, "cheating", "Cheating", AnimationVocabularyGroup.THEME),
      popular(227, "cuckold", "Cuckold", AnimationVocabularyGroup.THEME),
      popular(228, "netorare", "Netorare", AnimationVocabularyGroup.THEME, listOf("ntr")),
      popular(229, "cyberpunk", "Cyberpunk", AnimationVocabularyGroup.THEME),
      popular(230, "public", "Public", AnimationVocabularyGroup.THEME, epornerCategorySlug = "public"),
      popular(231, "outdoor", "Outdoor", AnimationVocabularyGroup.THEME, listOf("outdoors", "outdoor sex"), epornerCategorySlug = "outdoor"),
      popular(234, "yuri", "Yuri", AnimationVocabularyGroup.THEME, listOf("lesbian")),
      popular(235, "gay", "Gay", AnimationVocabularyGroup.THEME, listOf("gay animation")),
      popular(243, "christmas", "Christmas", AnimationVocabularyGroup.THEME),
    )
}
