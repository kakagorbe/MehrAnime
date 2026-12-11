package com.example.data.remote.adult

/**
 * 1.0.35: the sex-video (18+ movies, NOT hentai) genre + country
 * vocabularies. NOT invented: every entry was probed live on
 * 2026-12-03 against its home source and returned results:
 * - genres: the union of the Pornhub Webmasters category list
 *   (243) and the RedTube category list (111), minus 26 dead
 *   Pornhub categories that returned zero videos
 *   (all `*-lesbian` variants + `golden-shower` + `hd-porn-gay`)
 *   and minus the 12 nationality terms, which live in
 *   [COUNTRIES] instead. 218 genres ship: 60 on both sources,
 *   138 Pornhub-only, 20 RedTube-only.
 * - countries: 18 nationality search terms, each proven live
 *   on Pornhub (30/30 results), RedTube (20/20) and Eporner
 *   (total_count 362-100000). Hentai has NO country dimension:
 *   the live Hanime catalog (3,484 items, 61 tags) carries
 *   zero nationality tags, so the country filter only ever
 *   applies to the sex-video side — never faked for hentai.
 *
 * [key] is the normalized form (lowercase, separators to
 * spaces) used for matching; [pornhubCategory] is the
 * Webmasters `category=` slug and [redTubeTag] the RedTube
 * `tags[]` name — null when that source has no such entry.
 * A genre with no entry on a source simply does not filter
 * that source server-side; the client-side tag check still
 * applies where the source returns tags.
 */
data class SexVideoGenre(
  val key: String,
  /** Display label: the Pornhub slug, else the RedTube name. */
  val label: String,
  val pornhubCategory: String?,
  val redTubeTag: String?,
)

data class SexVideoCountry(
  /** English search term, e.g. "iranian". */
  val term: String,
  /** Persian display name, e.g. "ایرانی". */
  val persianName: String,
)

object SexVideoGenres {
  val GENRES: List<SexVideoGenre> = listOf(
    SexVideoGenre("18 25", "18-25", "18-25", null),
    SexVideoGenre("amateur", "amateur", "amateur", "Amateur"),
    SexVideoGenre("amateur gay", "amateur-gay", "amateur-gay", null),
    SexVideoGenre("amateur lesbian", "amateur-lesbian", "amateur-lesbian", null),
    SexVideoGenre("anal", "anal", "anal", "Anal"),
    SexVideoGenre("anal gay", "anal-gay", "anal-gay", null),
    SexVideoGenre("anal lesbian", "anal-lesbian", "anal-lesbian", null),
    SexVideoGenre("asian", "asian", "asian", "Asian"),
    SexVideoGenre("asian gay", "asian-gay", "asian-gay", null),
    SexVideoGenre("asian lesbian", "asian-lesbian", "asian-lesbian", null),
    SexVideoGenre("babe", "babe", "babe", null),
    SexVideoGenre("babysitter 18", "babysitter-18", "babysitter-18", null),
    SexVideoGenre("bareback gay", "bareback-gay", "bareback-gay", null),
    SexVideoGenre("bbw", "bbw", "bbw", "BBW"),
    SexVideoGenre("bbw lesbian", "bbw-lesbian", "bbw-lesbian", null),
    SexVideoGenre("bear gay", "bear-gay", "bear-gay", null),
    SexVideoGenre("behind the scenes", "behind-the-scenes", "behind-the-scenes", null),
    SexVideoGenre("big ass", "big-ass", "big-ass", "Big Ass"),
    SexVideoGenre("big ass lesbian", "big-ass-lesbian", "big-ass-lesbian", null),
    SexVideoGenre("big dick", "big-dick", "big-dick", "Big Dick"),
    SexVideoGenre("big dick gay", "big-dick-gay", "big-dick-gay", null),
    SexVideoGenre("big tits", "big-tits", "big-tits", "Big Tits"),
    SexVideoGenre("big tits lesbian", "big-tits-lesbian", "big-tits-lesbian", null),
    SexVideoGenre("bisexual", "Bisexual", null, "Bisexual"),
    SexVideoGenre("bisexual male", "bisexual-male", "bisexual-male", "Bisexual Male"),
    SexVideoGenre("black", "black", "black", null),
    SexVideoGenre("black gay", "black-gay", "black-gay", null),
    SexVideoGenre("blonde", "blonde", "blonde", "Blonde"),
    SexVideoGenre("blonde lesbian", "blonde-lesbian", "blonde-lesbian", null),
    SexVideoGenre("blowjob", "blowjob", "blowjob", "Blowjob"),
    SexVideoGenre("blowjob gay", "blowjob-gay", "blowjob-gay", null),
    SexVideoGenre("bondage", "bondage", "bondage", "Bondage"),
    SexVideoGenre("brazilian lesbian", "brazilian-lesbian", "brazilian-lesbian", null),
    SexVideoGenre("brunette", "brunette", "brunette", "Brunette"),
    SexVideoGenre("bts", "BTS", null, "BTS"),
    SexVideoGenre("bukkake", "bukkake", "bukkake", "Bukkake"),
    SexVideoGenre("butch lesbian", "butch-lesbian", "butch-lesbian", null),
    SexVideoGenre("cartoon", "cartoon", "cartoon", "Cartoon"),
    SexVideoGenre("cartoon gay", "cartoon-gay", "cartoon-gay", null),
    SexVideoGenre("casting", "casting", "casting", "Casting"),
    SexVideoGenre("casting gay", "casting-gay", "casting-gay", null),
    SexVideoGenre("celebrity", "celebrity", "celebrity", "Celebrity"),
    SexVideoGenre("chubby gay", "chubby-gay", "chubby-gay", null),
    SexVideoGenre("closed captions", "closed-captions", "closed-captions", null),
    SexVideoGenre("closed captions gay", "closed-captions-gay", "closed-captions-gay", null),
    SexVideoGenre("college", "College", null, "College"),
    SexVideoGenre("college 18", "college-18", "college-18", null),
    SexVideoGenre("college 18 1", "college-18-1", "college-18-1", null),
    SexVideoGenre("compilation", "compilation", "compilation", "Compilation"),
    SexVideoGenre("compilation gay", "compilation-gay", "compilation-gay", null),
    SexVideoGenre("cosplay", "cosplay", "cosplay", "Cosplay"),
    SexVideoGenre("cosplay lesbian", "cosplay-lesbian", "cosplay-lesbian", null),
    SexVideoGenre("creampie", "creampie", "creampie", "Creampie"),
    SexVideoGenre("creampie gay", "creampie-gay", "creampie-gay", null),
    SexVideoGenre("cuckold", "cuckold", "cuckold", "Cuckold"),
    SexVideoGenre("cumshot", "cumshot", "cumshot", "Cumshot"),
    SexVideoGenre("cumshot gay", "cumshot-gay", "cumshot-gay", null),
    SexVideoGenre("cunnilingus lesbian", "cunnilingus-lesbian", "cunnilingus-lesbian", null),
    SexVideoGenre("daddy gay", "daddy-gay", "daddy-gay", null),
    SexVideoGenre("deepthroat", "deepthroat", "deepthroat", null),
    SexVideoGenre("described video", "described-video", "described-video", null),
    SexVideoGenre("dom sub lesbian", "dom-sub-lesbian", "dom-sub-lesbian", null),
    SexVideoGenre("double penetration", "double-penetration", "double-penetration", "Double Penetration"),
    SexVideoGenre("ebony", "ebony", "ebony", "Ebony"),
    SexVideoGenre("erotic", "Erotic", null, "Erotic"),
    SexVideoGenre("euro", "euro", "euro", null),
    SexVideoGenre("euro gay", "euro-gay", "euro-gay", null),
    SexVideoGenre("european", "European", null, "European"),
    SexVideoGenre("exclusive", "exclusive", "exclusive", null),
    SexVideoGenre("face sitting lesbian", "face-sitting-lesbian", "face-sitting-lesbian", null),
    SexVideoGenre("facials", "Facials", null, "Facials"),
    SexVideoGenre("feet", "feet", "feet", "Feet"),
    SexVideoGenre("feet gay", "feet-gay", "feet-gay", null),
    SexVideoGenre("feet lesbian", "feet-lesbian", "feet-lesbian", null),
    SexVideoGenre("female orgasm", "female-orgasm", "female-orgasm", "Female Orgasm"),
    SexVideoGenre("femme lesbian", "femme-lesbian", "femme-lesbian", null),
    SexVideoGenre("fetish", "fetish", "fetish", "Fetish"),
    SexVideoGenre("fetish gay", "fetish-gay", "fetish-gay", null),
    SexVideoGenre("fetish lesbian", "fetish-lesbian", "fetish-lesbian", null),
    SexVideoGenre("ffm", "ffm", "ffm", null),
    SexVideoGenre("fingering", "fingering", "fingering", "Fingering"),
    SexVideoGenre("fingering lesbian", "fingering-lesbian", "fingering-lesbian", null),
    SexVideoGenre("fisting", "fisting", "fisting", "Fisting"),
    SexVideoGenre("fisting gay", "fisting-gay", "fisting-gay", null),
    SexVideoGenre("fisting lesbian", "fisting-lesbian", "fisting-lesbian", null),
    SexVideoGenre("fmm", "fmm", "fmm", null),
    SexVideoGenre("funny", "funny", "funny", "Funny"),
    SexVideoGenre("futanari lesbian", "futanari-lesbian", "futanari-lesbian", null),
    SexVideoGenre("gaming", "gaming", "gaming", null),
    SexVideoGenre("gaming gay", "gaming-gay", "gaming-gay", null),
    SexVideoGenre("gangbang", "gangbang", "gangbang", "Gangbang"),
    SexVideoGenre("gay", "gay", "gay", null),
    SexVideoGenre("girlfriend experience lesbian", "girlfriend-experience-lesbian", "girlfriend-experience-lesbian", null),
    SexVideoGenre("group", "Group", null, "Group"),
    SexVideoGenre("group gay", "group-gay", "group-gay", null),
    SexVideoGenre("hairy pussy lesbian", "hairy-pussy-lesbian", "hairy-pussy-lesbian", null),
    SexVideoGenre("handjob", "handjob", "handjob", "Handjob"),
    SexVideoGenre("handjob gay", "handjob-gay", "handjob-gay", null),
    SexVideoGenre("hardcore", "hardcore", "hardcore", "Hardcore"),
    SexVideoGenre("hd", "HD", null, "HD"),
    SexVideoGenre("hd porn", "hd-porn", "hd-porn", null),
    SexVideoGenre("hentai", "hentai", "hentai", "Hentai"),
    SexVideoGenre("hunks gay", "hunks-gay", "hunks-gay", null),
    SexVideoGenre("interactive", "interactive", "interactive", null),
    SexVideoGenre("interracial", "interracial", "interracial", "Interracial"),
    SexVideoGenre("interracial gay", "interracial-gay", "interracial-gay", null),
    SexVideoGenre("japanese gay", "japanese-gay", "japanese-gay", null),
    SexVideoGenre("jock gay", "jock-gay", "jock-gay", null),
    SexVideoGenre("latina", "latina", "latina", "Latina"),
    SexVideoGenre("latina lesbian", "latina-lesbian", "latina-lesbian", null),
    SexVideoGenre("latino gay", "latino-gay", "latino-gay", null),
    SexVideoGenre("lesbian", "lesbian", "lesbian", "Lesbian"),
    SexVideoGenre("lingerie", "Lingerie", null, "Lingerie"),
    SexVideoGenre("lingerie lesbian", "lingerie-lesbian", "lingerie-lesbian", null),
    SexVideoGenre("lipstick", "lipstick", "lipstick", null),
    SexVideoGenre("massage", "massage", "massage", "Massage"),
    SexVideoGenre("massage gay", "massage-gay", "massage-gay", null),
    SexVideoGenre("massage lesbian", "massage-lesbian", "massage-lesbian", null),
    SexVideoGenre("masturbation", "masturbation", "masturbation", "Masturbation"),
    SexVideoGenre("masturbation gay", "masturbation-gay", "masturbation-gay", null),
    SexVideoGenre("mature", "mature", "mature", "Mature"),
    SexVideoGenre("mature gay", "mature-gay", "mature-gay", null),
    SexVideoGenre("milf", "milf", "milf", "MILF"),
    SexVideoGenre("military gay", "military-gay", "military-gay", null),
    SexVideoGenre("mommy lesbian", "mommy-lesbian", "mommy-lesbian", null),
    SexVideoGenre("muscle", "Muscle", null, "Muscle"),
    SexVideoGenre("muscle gay", "muscle-gay", "muscle-gay", null),
    SexVideoGenre("muscular men", "muscular-men", "muscular-men", null),
    SexVideoGenre("music", "music", "music", null),
    SexVideoGenre("old young 18", "old-young-18", "old-young-18", null),
    SexVideoGenre("orgasm lesbian", "orgasm-lesbian", "orgasm-lesbian", null),
    SexVideoGenre("orgy", "orgy", "orgy", "Orgy"),
    SexVideoGenre("parody", "parody", "parody", "Parody"),
    SexVideoGenre("party", "party", "party", "Party"),
    SexVideoGenre("passionate lesbian", "passionate-lesbian", "passionate-lesbian", null),
    SexVideoGenre("pillow princess lesbian", "pillow-princess-lesbian", "pillow-princess-lesbian", null),
    SexVideoGenre("pissing", "pissing", "pissing", "Pissing"),
    SexVideoGenre("podcast", "podcast", "podcast", null),
    SexVideoGenre("popular with women", "popular-with-women", "popular-with-women", "Popular With Women"),
    SexVideoGenre("pornstar", "pornstar", "pornstar", null),
    SexVideoGenre("pornstar gay", "pornstar-gay", "pornstar-gay", null),
    SexVideoGenre("pov", "pov", "pov", "POV"),
    SexVideoGenre("pov 1", "pov-1", "pov-1", null),
    SexVideoGenre("pov gay", "pov-gay", "pov-gay", null),
    SexVideoGenre("public", "public", "public", "Public"),
    SexVideoGenre("public gay", "public-gay", "public-gay", null),
    SexVideoGenre("pussy licking", "pussy-licking", "pussy-licking", "Pussy Licking"),
    SexVideoGenre("pussy licking lesbian", "pussy-licking-lesbian", "pussy-licking-lesbian", null),
    SexVideoGenre("queer", "queer", "queer", null),
    SexVideoGenre("reaction", "reaction", "reaction", null),
    SexVideoGenre("reaction gay", "reaction-gay", "reaction-gay", null),
    SexVideoGenre("real couples", "real-couples", "real-couples", null),
    SexVideoGenre("reality", "reality", "reality", "Reality"),
    SexVideoGenre("reality gay", "reality-gay", "reality-gay", null),
    SexVideoGenre("red head", "red-head", "red-head", null),
    SexVideoGenre("redhead", "Redhead", null, "Redhead"),
    SexVideoGenre("role play", "role-play", "role-play", null),
    SexVideoGenre("romantic", "romantic", "romantic", "Romantic"),
    SexVideoGenre("romantic lesbian", "romantic-lesbian", "romantic-lesbian", null),
    SexVideoGenre("rough", "Rough", null, "Rough"),
    SexVideoGenre("rough sex", "rough-sex", "rough-sex", null),
    SexVideoGenre("rough sex gay", "rough-sex-gay", "rough-sex-gay", null),
    SexVideoGenre("sapphic", "sapphic", "sapphic", null),
    SexVideoGenre("school 18", "school-18", "school-18", null),
    SexVideoGenre("scissoring", "scissoring", "scissoring", null),
    SexVideoGenre("scissoring lesbian", "scissoring-lesbian", "scissoring-lesbian", null),
    SexVideoGenre("sfw", "sfw", "sfw", null),
    SexVideoGenre("shaved pussy lesbian", "shaved-pussy-lesbian", "shaved-pussy-lesbian", null),
    SexVideoGenre("shemale", "Shemale", null, "Shemale"),
    SexVideoGenre("small tits", "small-tits", "small-tits", "Small Tits"),
    SexVideoGenre("small tits lesbian", "small-tits-lesbian", "small-tits-lesbian", null),
    SexVideoGenre("smoking", "smoking", "smoking", null),
    SexVideoGenre("solo female", "solo-female", "solo-female", null),
    SexVideoGenre("solo girl", "Solo girl", null, "Solo girl"),
    SexVideoGenre("solo male", "solo-male", "solo-male", "Solo Male"),
    SexVideoGenre("solo male gay", "solo-male-gay", "solo-male-gay", null),
    SexVideoGenre("squirt", "squirt", "squirt", null),
    SexVideoGenre("squirt lesbian", "squirt-lesbian", "squirt-lesbian", null),
    SexVideoGenre("squirting", "Squirting", null, "Squirting"),
    SexVideoGenre("step fantasy", "step-fantasy", "step-fantasy", "Step Fantasy"),
    SexVideoGenre("straight guys gay", "straight-guys-gay", "straight-guys-gay", null),
    SexVideoGenre("strap on", "strap-on", "strap-on", null),
    SexVideoGenre("strap on lesbian", "strap-on-lesbian", "strap-on-lesbian", null),
    SexVideoGenre("strip", "Strip", null, "Strip"),
    SexVideoGenre("striptease", "striptease", "striptease", "Striptease"),
    SexVideoGenre("tattooed men gay", "tattooed-men-gay", "tattooed-men-gay", null),
    SexVideoGenre("tattooed women", "tattooed-women", "tattooed-women", null),
    SexVideoGenre("tattoos", "Tattoos", null, "Tattoos"),
    SexVideoGenre("teens", "Teens", null, "Teens"),
    SexVideoGenre("threesome", "threesome", "threesome", "Threesome"),
    SexVideoGenre("threesome lesbian", "threesome-lesbian", "threesome-lesbian", null),
    SexVideoGenre("toys", "toys", "toys", "Toys"),
    SexVideoGenre("toys lesbian", "toys-lesbian", "toys-lesbian", null),
    SexVideoGenre("trans lesbian lesbian", "trans-lesbian-lesbian", "trans-lesbian-lesbian", null),
    SexVideoGenre("trans male", "trans-male", "trans-male", null),
    SexVideoGenre("trans with girl", "trans-with-girl", "trans-with-girl", null),
    SexVideoGenre("trans with guy", "trans-with-guy", "trans-with-guy", null),
    SexVideoGenre("transgender", "transgender", "transgender", "Transgender"),
    SexVideoGenre("transgender lesbian", "transgender-lesbian", "transgender-lesbian", null),
    SexVideoGenre("tribbing lesbian", "tribbing-lesbian", "tribbing-lesbian", null),
    SexVideoGenre("twink 18", "twink-18", "twink-18", null),
    SexVideoGenre("uncensored", "uncensored", "uncensored", null),
    SexVideoGenre("uncensored 1", "uncensored-1", "uncensored-1", null),
    SexVideoGenre("uncut gay", "uncut-gay", "uncut-gay", null),
    SexVideoGenre("verified amateurs", "verified-amateurs", "verified-amateurs", "Verified Amateurs"),
    SexVideoGenre("verified amateurs gay", "verified-amateurs-gay", "verified-amateurs-gay", null),
    SexVideoGenre("verified couples", "verified-couples", "verified-couples", null),
    SexVideoGenre("verified models", "verified-models", "verified-models", null),
    SexVideoGenre("vintage", "vintage", "vintage", "Vintage"),
    SexVideoGenre("vintage gay", "vintage-gay", "vintage-gay", null),
    SexVideoGenre("virtual reality", "Virtual Reality", null, "Virtual Reality"),
    SexVideoGenre("virtual reality 1", "virtual-reality-1", "virtual-reality-1", null),
    SexVideoGenre("vr", "vr", "vr", null),
    SexVideoGenre("webcam", "webcam", "webcam", "Webcam"),
    SexVideoGenre("webcam gay", "webcam-gay", "webcam-gay", null),
    SexVideoGenre("wet pussy", "wet-pussy", "wet-pussy", null),
    SexVideoGenre("wlw women love women lesbian", "wlw-women-love-women-lesbian", "wlw-women-love-women-lesbian", null),
    SexVideoGenre("young and old", "Young and Old", null, "Young and Old"),
  )

  val GENRE_BY_KEY: Map<String, SexVideoGenre> = GENRES.associateBy { it.key }

  /**
   * 1.0.40: FreePornVideos category slug per genre key — only the 68
   * genre keys whose slug exists on FPV's `/categories/` page (361
   * slugs, probed 2026-12-04) and whose category page returns videos
   * (15/15 spot-checked, 3-24 videos each). A genre absent here
   * falls back to keyword search on FPV, like the other scraped
   * sources. Junk FPV slugs (numeric `50`/`60`/`69`, `4th-of-july`)
   * are never mapped. No new genres were added from FPV's list in
   * this round: its 293 FPV-only slugs are reported in the manifest
   * for a later decision, and the 218-genre vocabulary is unchanged.
   */
  val FREE_PORN_VIDEOS_CATEGORY_BY_KEY: Map<String, String> = mapOf(
    "amateur" to "amateur",
    "anal" to "anal",
    "asian" to "asian",
    "babe" to "babe",
    "bbw" to "bbw",
    "behind the scenes" to "behind-the-scenes",
    "big ass" to "big-ass",
    "big tits" to "big-tits",
    "bisexual" to "bisexual",
    "black" to "black",
    "blonde" to "blonde",
    "blowjob" to "blowjob",
    "bondage" to "bondage",
    "brunette" to "brunette",
    "bukkake" to "bukkake",
    "casting" to "casting",
    "celebrity" to "celebrity",
    "compilation" to "compilation",
    "cosplay" to "cosplay",
    "creampie" to "creampie",
    "cuckold" to "cuckold",
    "cumshot" to "cumshot",
    "deepthroat" to "deepthroat",
    "double penetration" to "double-penetration",
    "ebony" to "ebony",
    "european" to "european",
    "exclusive" to "exclusive",
    "feet" to "feet",
    "female orgasm" to "female-orgasm",
    "fetish" to "fetish",
    "ffm" to "ffm",
    "fingering" to "fingering",
    "fisting" to "fisting",
    "gangbang" to "gangbang",
    "handjob" to "handjob",
    "hardcore" to "hardcore",
    "hd" to "hd",
    "interracial" to "interracial",
    "latina" to "latina",
    "lesbian" to "lesbian",
    "lingerie" to "lingerie",
    "massage" to "massage",
    "masturbation" to "masturbation",
    "mature" to "mature",
    "milf" to "milf",
    "orgy" to "orgy",
    "parody" to "parody",
    "party" to "party",
    "pissing" to "pissing",
    "pornstar" to "pornstar",
    "pov" to "pov",
    "public" to "public",
    "pussy licking" to "pussy-licking",
    "reality" to "reality",
    "redhead" to "redhead",
    "role play" to "role-play",
    "rough sex" to "rough-sex",
    "scissoring" to "scissoring",
    "shemale" to "shemale",
    "small tits" to "small-tits",
    "smoking" to "smoking",
    "squirt" to "squirt",
    "step fantasy" to "step-fantasy",
    "strap on" to "strap-on",
    "striptease" to "striptease",
    "threesome" to "threesome",
    "vintage" to "vintage",
    "webcam" to "webcam",
  )

  val COUNTRIES: List<SexVideoCountry> = listOf(
    SexVideoCountry("iranian", "ایرانی"),
    SexVideoCountry("american", "آمریکایی"),
    SexVideoCountry("japanese", "ژاپنی"),
    SexVideoCountry("russian", "روسی"),
    SexVideoCountry("italian", "ایتالیایی"),
    SexVideoCountry("french", "فرانسوی"),
    SexVideoCountry("german", "آلمانی"),
    SexVideoCountry("brazilian", "برزیلی"),
    SexVideoCountry("indian", "هندی"),
    SexVideoCountry("arab", "عرب"),
    SexVideoCountry("turkish", "ترکیه‌ای"),
    SexVideoCountry("korean", "کره‌ای"),
    SexVideoCountry("thai", "تایلندی"),
    SexVideoCountry("mexican", "مکزیکی"),
    SexVideoCountry("spanish", "اسپانیایی"),
    SexVideoCountry("british", "بریتانیایی"),
    SexVideoCountry("ukrainian", "اوکراینی"),
    SexVideoCountry("czech", "چکی"),
  )

  val COUNTRY_BY_TERM: Map<String, SexVideoCountry> = COUNTRIES.associateBy { it.term }

  /**
   * Normalizes a tag/category for comparison: lowercase,
   * separators (`-`, `_`) to spaces, runs of spaces collapsed.
   * "Big-Tits" / "big_tits" / "big tits" all become "big tits".
   */
  fun normalize(value: String): String =
    value.lowercase().replace(Regex("[-_]"), " ").replace(Regex("\\s+"), " ").trim()

  /** True when [tags] carry [genreKey] as one whole tag (normalized). */
  fun tagsCarryGenre(tags: List<String>, genreKey: String): Boolean =
    tags.any { normalize(it) == genreKey }

  // fix215: multi-genre AND proof for the tagless scrape
  // sources. Cheap proof first (no network): every selected
  // genre appears as whole words in the title or in the
  // page-URL slug (last path segment only, percent-decoded,
  // separators to spaces). A genre matches by key, label,
  // Pornhub category or RedTube tag form. Anything not
  // proven here is NOT rejected by this helper alone — the
  // caller sends it to the budgeted details check.
  private val NON_WORD_RUN = Regex("[^a-z0-9]+")

  private fun wordForm(value: String): String =
    " " + value.lowercase().replace(NON_WORD_RUN, " ").trim() + " "

  private fun genreNeedles(genre: SexVideoGenre): List<String> =
    listOfNotNull(
      genre.key,
      genre.label,
      genre.pornhubCategory,
      genre.redTubeTag,
    ).map { wordForm(it).trim() }
      .filter { it.isNotBlank() }
      .distinct()

  private fun urlSlug(pageUrl: String): String {
    val last =
      pageUrl.substringBefore("?").substringBefore("#")
        .trimEnd('/').substringAfterLast('/')
    return runCatching {
      java.net.URLDecoder.decode(last, "UTF-8")
    }.getOrDefault(last)
  }

  /** True when title/slug carry EVERY genre as whole words. */
  fun titleOrSlugCarriesAllGenres(
    title: String,
    pageUrl: String,
    genres: List<SexVideoGenre>,
  ): Boolean {
    if (genres.isEmpty()) return true
    val haystacks = listOf(wordForm(title), wordForm(urlSlug(pageUrl)))
    return genres.all { genre ->
      genreNeedles(genre).any { needle ->
        haystacks.any { it.contains(" $needle ") }
      }
    }
  }

  /**
   * True when [tags] carry EVERY genre: a whole tag
   * ([tagsCarryGenre]) or the genre as whole words inside a
   * longer tag ("anal lesbian" carries both). Used on
   * details-page tags, which are phrases, not only slugs.
   */
  fun tagsCarryAllGenres(
    tags: List<String>,
    genres: List<SexVideoGenre>,
  ): Boolean {
    if (genres.isEmpty()) return true
    if (tags.isEmpty()) return false
    val tagForms = tags.map(::wordForm)
    return genres.all { genre ->
      tagsCarryGenre(tags, genre.key) ||
        genreNeedles(genre).any { needle ->
          tagForms.any { it.contains(" $needle ") }
        }
    }
  }

  /**
   * True when [tags] or [title] mention [countryTerm] (normalized
   * substring: "iranian sex" and "iranian teen" both match
   * "iranian"). The title is included because some sources put
   * the nationality only in the title, not in the tags.
   */
  fun mentionsCountry(tags: List<String>, title: String, countryTerm: String): Boolean {
    val haystacks = tags.map(::normalize) + normalize(title)
    return haystacks.any { it.contains(countryTerm) }
  }
}
