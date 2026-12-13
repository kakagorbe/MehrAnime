package com.example.domain.model

/**
 * 1.0.71: the adults comics section («کمیک هنتای»).
 *
 * Comics are deliberately NOT [Anime] rows: they have their own id
 * space (a String, "source:sourceKey"), their own details/reader
 * screens and their own progress tables, so a comic can never leak
 * into the main home Continue Watching row, the watchlist or the
 * episode-progress machinery. The source kind is internal routing
 * only — source names never appear in the UI.
 */
enum class ComicSourceKind {
  NHENTAI,
  MANHWA18,
  // 1.0.72: the next four healthy sources from the research.
  EHENTAI,
  THREEHENTAI,
  HENTAIFOX,
  MANGADISTRICT,
  // 1.0.73: five more — doujins plus four nhentai-catalogue
  // mirrors/clones (their overlap is deduplicated by title in
  // the repository merge).
  DOUJINS,
  IMHENTAI,
  NHENTAI_TO,
  NHENTAI_XXX,
  HENTAIERA,
  // 1.0.74: three more healthy sources from the research —
  // western/rule34 comics, another doujin archive and the
  // 3hentai mirror. (The paheal booru was probed and dropped:
  // its tagging policy forbids content tags, so the mandatory
  // tag blacklist cannot actually filter it.)
  MULTPORN,
  HENTAIREAD,
  THREEHENTAI_TO,
  // 1.0.76: hdporncomics.com — western/parody archive, the
  // fifteenth source (tag-based search only; the site has no
  // working text search).
  HDPORNCOMICS,
}

enum class ComicType {
  MANGA,
  MANHWA,
  COMIC,
}

enum class ComicCountry {
  JAPAN,
  KOREA,
  WESTERN,
}

enum class ComicStatus {
  ONGOING,
  COMPLETED,
  HIATUS,
  UNKNOWN,
}

enum class ComicSort {
  NEWEST,
  POPULAR,
}

enum class ComicLanguage {
  ENGLISH,
  JAPANESE,
}

/**
 * Vocabulary group of one filter option — the comic twin of the
 * animation vocabulary groups. TAG is the old genre dimension;
 * PARODY / CHARACTER / ARTIST / GROUP are the dimensions Amin
 * could not reach before (a parody like Komi-san is not a genre
 * and never appeared in the old genre list). CATEGORY is kept
 * for sources whose vocabulary names one.
 */
enum class ComicTagGroup {
  TAG,
  PARODY,
  CHARACTER,
  ARTIST,
  GROUP,
  CATEGORY,
}

/**
 * One genre/tag filter option. The vocabulary is the union of what
 * the live sources really offer: each source that knows the genre
 * fills its own key field (nhentai tag id/name, manhwa18 slug, and
 * since 1.0.72 the e-hentai namespaced tag, the 3hentai and
 * hentaifox tag slugs and the mangadistrict genre slug). An option
 * present on several sides carries every key, so picking it
 * searches all of them; a one-sided option searches only the side
 * that has it — never a faked match.
 */
data class ComicGenreOption(
  val key: String,
  val label: String,
  val nhentaiTagId: Int? = null,
  val nhentaiTagName: String? = null,
  val manhwaSlug: String? = null,
  /** Namespaced e-hentai tag, e.g. "female:big breasts". */
  val ehentaiTag: String? = null,
  val threeHentaiSlug: String? = null,
  val hentaiFoxSlug: String? = null,
  val mangaDistrictSlug: String? = null,
  // 1.0.73: doujins numeric tag id; the four mirrors share the
  // nhentai tag-slug vocabulary (sole-female, big-breasts, …).
  val doujinsTagId: Int? = null,
  val imhentaiSlug: String? = null,
  val nhentaiToSlug: String? = null,
  val nhentaiXxxSlug: String? = null,
  val hentaiEraSlug: String? = null,
  // 1.0.74: multporn category slug, hentairead genre slug and
  // the 3hentai.to tag slug.
  val multpornSlug: String? = null,
  val hentaiReadSlug: String? = null,
  val threeHentaiToSlug: String? = null,
  // 1.0.76: hdporncomics tag slug (elongated spellings kept
  // verbatim — big-breastss is the real archive slug).
  val hdPornComicsSlug: String? = null,
  /** Which vocabulary dimension this option belongs to. */
  val group: ComicTagGroup = ComicTagGroup.TAG,
  /** Largest real source count, 0 when no source published one. */
  val count: Long = 0L,
  val aliases: List<String> = emptyList(),
  /** Fixed popular-chip rank (tag group only), null otherwise. */
  val popularRank: Int? = null,
) {
  val searchText: String
    get() = (listOf(label, key) + aliases).joinToString(" ")
}

/** The full comics search filter set. Null/empty = no restriction. */
data class ComicFilters(
  val query: String = "",
  val type: ComicType? = null,
  // 1.0.79: genres are a real multi-select set (AND), like every
  // other search section — the single nullable genre made picking
  // a second genre silently replace the first.
  val genres: Set<ComicGenreOption> = emptySet(),
  val country: ComicCountry? = null,
  val status: ComicStatus? = null,
  val language: ComicLanguage? = null,
  val sort: ComicSort = ComicSort.NEWEST,
) {
  /** How many filters are active — the badge on the filter button. */
  val activeCount: Int
    get() =
      genres.size +
        listOf(type, country, status, language).count { it != null } +
        if (sort != ComicSort.NEWEST) 1 else 0
}

/**
 * fix215: one typed tag-evidence reference on a comic, in the
 * serving source's own vocabulary: [dimension] separates kinds
 * that share a name (tag vs parody vs character, e-hentai
 * female vs male), [key] is the source-native key inside that
 * dimension (slug or slugified name, lowercased). Evidence only
 * — the shown genre labels stay in [ComicSummary.genres].
 */
data class ComicTagRef(
  val dimension: String,
  val key: String,
)

/** One comic card (home row / search grid / see-all list). */
data class ComicSummary(
  /** "source:sourceKey" (see comicIdOf) — never an Anime id. */
  val id: String,
  val source: ComicSourceKind,
  val sourceKey: String,
  val title: String,
  val coverUrl: String?,
  val type: ComicType,
  val country: ComicCountry,
  val status: ComicStatus,
  val genres: List<String> = emptyList(),
  val chapterCount: Int? = null,
  val pageCount: Int? = null,
  val rating: Double? = null,
  val views: Long? = null,
  val favorites: Long? = null,
  val updatedAtEpochSec: Long? = null,
  /**
   * fix215: typed tag evidence for multi-genre AND proof, in
   * this source's own vocabulary. Null = the card carries no
   * usable evidence; a list (possibly partial) is what the card
   * or details page really named.
   */
  val tagRefs: List<ComicTagRef>? = null,
  /**
   * fix215: true when [tagRefs] is the comic's complete tag
   * set, so a missing expected ref proves non-membership.
   * False = partial evidence: presence proves, absence is
   * unknown and the details page decides.
   */
  val tagRefsComplete: Boolean = false,
  /**
   * fix230: covers of the same item on the NEXT sources, in
   * client-priority order, harvested from the verified dedupe
   * copies the merge used to throw away. The UI tries
   * [coverUrl] first and these only on error, sequentially —
   * a healthy cover never pays for the fallback.
   */
  val coverFallbackUrls: List<String> = emptyList(),
)

data class ComicChapter(
  /** Source chapter key: a manhwa chapter slug, or "gallery". */
  val id: String,
  val number: Double,
  val title: String,
  val publishedAtEpochSec: Long? = null,
  val pageCount: Int? = null,
)

/** Classic details payload: summary + synopsis + chapter list. */
data class ComicDetails(
  val summary: ComicSummary,
  val alternateTitle: String? = null,
  val synopsis: String? = null,
  val authors: List<String> = emptyList(),
  val artists: List<String> = emptyList(),
  val language: String? = null,
  /** Oldest first, always — the UI sort button reverses a copy. */
  val chapters: List<ComicChapter> = emptyList(),
)

/** One readable page image. */
data class ComicPageImage(
  val index: Int,
  val imageUrl: String,
  val thumbnailUrl: String? = null,
  val width: Int? = null,
  val height: Int? = null,
)

/** A chapter opened for reading, with its neighbours for the end card. */
data class ComicChapterContent(
  val comicId: String,
  val chapter: ComicChapter,
  val pages: List<ComicPageImage>,
  val previousChapterId: String? = null,
  val nextChapterId: String? = null,
)

/** One merged page of search/browse results. */
data class ComicListPage(
  val items: List<ComicSummary>,
  val hasMore: Boolean,
  /**
   * fix215: true when multi-genre verification could not check
   * every candidate (check cap, details error/timeout or partial
   * evidence) and dropped the unchecked ones — the page is
   * honest but possibly short, so the repository caches it only
   * briefly. [hasMore] is unaffected.
   */
  val incomplete: Boolean = false,
)

/**
 * The Library «ادامه خواندن» row — one per comic, last read first.
 * Lives only in the gated Library history; never on any home row.
 */
data class ComicContinueReading(
  val comicId: String,
  val title: String,
  val coverUrl: String?,
  val chapterId: String,
  val chapterTitle: String,
  val pageIndex: Int,
  val pageCount: Int,
  val updatedAtEpochMs: Long,
  /**
   * fix230: stored cover file (file URI) when this comic was
   * downloaded — the Library card tries it before [coverUrl].
   */
  val localCoverUrl: String? = null,
  /** fix230: next-source covers, tried after [coverUrl]. */
  val coverFallbackUrls: List<String> = emptyList(),
) {
  val progressFraction: Float
    get() =
      if (pageCount <= 0) 0f
      else ((pageIndex + 1).toFloat() / pageCount.toFloat()).coerceIn(0f, 1f)
}

/** Per-chapter reading progress, for the details chapter ticks. */
data class ComicChapterProgress(
  val comicId: String,
  val chapterId: String,
  val pageIndex: Int,
  val pageCount: Int,
  val updatedAtEpochMs: Long,
) {
  val isFinished: Boolean
    get() = pageCount > 0 && pageIndex >= pageCount - 1

  val progressFraction: Float
    get() =
      if (pageCount <= 0) 0f
      else ((pageIndex + 1).toFloat() / pageCount.toFloat()).coerceIn(0f, 1f)
}
