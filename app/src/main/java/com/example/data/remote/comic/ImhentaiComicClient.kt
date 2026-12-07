package com.example.data.remote.comic

import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicSourceKind
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import okhttp3.OkHttpClient

/**
 * 1.0.73: imhentai.to — nhentai-catalogue mirror, HTML only,
 * live-verified through the adult proxy in this round's probe.
 *
 * Routes: browse `/language/<lang>/`, `/category/<cat>/`,
 * `/tag/<slug>/` (all `?page=N`), search `/search/?q=<text>`,
 * popular `/popular/` (no query combination — probed), details
 * `/g/<id>/`. No popular-tags page exists, so the genre
 * vocabulary comes from the repository merge slugifying labels
 * into this mirror's standard tag slugs.
 *
 * Covers/pages live on supercdn.site (webp; page N is
 * `galleries/<media>/<N>.webp`, thumbnail `<N>t.webp` — both
 * verified). The media id is read from the details HTML, never
 * derived from the gallery id.
 */
class ImhentaiComicClient(
  okHttpClient: OkHttpClient,
) : NhentaiCloneClient(okHttpClient) {

  override val kind: ComicSourceKind = ComicSourceKind.IMHENTAI
  override val base: String = "https://imhentai.to"
  override val searchParam: String = "q"
  override val englishSlug: String = "english"
  override val popularSupported: Boolean = true
  override val popularWithQuery: Boolean = false
  override val genreVocabUrl: String? = null

  override fun genreSlugOf(filters: ComicFilters): String? =
    filters.genres.firstOrNull()?.imhentaiSlug

  override fun genreOption(slug: String, label: String): ComicGenreOption =
    ComicGenreOption(key = "imhentai:$slug", label = label, imhentaiSlug = slug)

  override fun popularUrl(filters: ComicFilters, page: Int): String =
    paged("$base/popular/", page)

  override fun detailsUrl(sourceKey: String): String =
    "$base/g/${comicEncode(sourceKey)}/"

  override fun parseCards(html: String): List<Card> {
    val cards = ArrayList<Card>()
    val seen = HashSet<String>()
    for (match in CARD_REGEX.findAll(html)) {
      val id = match.groupValues[3]
      if (!seen.add(id)) continue
      val title = comicDecodeEntities(match.groupValues[5]).trim()
      if (title.isBlank()) continue
      val (type, country) = typeCountryOf(match.groupValues[1])
      cards.add(
        Card(
          summary =
            ComicSummary(
              id = comicIdOf(kind, id),
              source = kind,
              sourceKey = id,
              title = title,
              coverUrl =
                comicDecodeEntities(match.groupValues[4]).trim()
                  .takeIf { it.isNotBlank() },
              type = type,
              country = country,
              status = ComicStatus.COMPLETED,
            ),
          language = match.groupValues[2].trim().lowercase(),
        )
      )
    }
    return cards
  }

  override fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val title = comicFirstGroup(html, H1_REGEX).orEmpty()
    val alternate = comicFirstGroup(html, H2_REGEX)
    val cover = comicFirstGroup(html, COVER_REGEX)
    val info = parseInfoBlocks(html)
    val pageCount =
      comicFirstGroup(html, PAGES_REGEX)?.toIntOrNull()
        ?: THUMB_REGEX.findAll(html).count().takeIf { it > 0 }
        ?: 0
    val pageBase =
      comicFirstGroup(html, PAGE_BASE_REGEX)?.let { "$it/" }.orEmpty()
    val (type, country) =
      typeCountryOf(info["Category"]?.firstOrNull().orEmpty())
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover,
        type = type,
        country = country,
        status = ComicStatus.COMPLETED,
        genres = info["Tags"].orEmpty().distinct(),
        chapterCount = 1,
        pageCount = pageCount.takeIf { it > 0 },
      )
    val details =
      ComicDetails(
        summary = summary,
        alternateTitle = alternate?.takeIf { it != title },
        artists = info["Artists"].orEmpty().distinct(),
        authors = info["Groups"].orEmpty().distinct(),
        language = info["Languages"]?.firstOrNull(),
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              pageCount = summary.pageCount,
            )
          ),
      )
    return ParsedDetails(
      details = details,
      pageBaseUrl = pageBase,
      pageCount = pageCount,
      thumbExt = "webp",
      fullExt = "webp",
    )
  }

  /** Label -> values from the galleries_info blocks. */
  private fun parseInfoBlocks(html: String): Map<String, List<String>> {
    val info = LinkedHashMap<String, List<String>>()
    for (block in INFO_BLOCK_REGEX.findAll(html)) {
      val label = block.groupValues[1].trim().removeSuffix(":")
      val values =
        INFO_LINK_REGEX.findAll(block.groupValues[2])
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() }
          .toList()
      if (values.isNotEmpty()) info[label] = values
    }
    return info
  }

  companion object {
    private val CARD_REGEX =
      Regex(
        "cat_flag cat_(\\w+)\">\\s*<a href=\"/language/([^\"/]+)/\">.{0,400}?" +
          "<a href=\"/g/(\\d+)/\">\\s*<img[^>]+data-src=\"([^\"]+)\".{0,600}?" +
          "<h2 class=\"gallery_title\"><a href=\"/g/\\d+/\">(.+?)</a>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val H1_REGEX = Regex("<h1[^>]*>([^<]+)</h1>")
    private val H2_REGEX = Regex("<h2[^>]*>([^<]+)</h2>")
    private val COVER_REGEX =
      Regex("(https://supercdn\\.site/galleries/\\d+/cover\\.webp)")
    private val PAGE_BASE_REGEX =
      Regex("(https://supercdn\\.site/galleries/\\d+)/\\d+t\\.webp")
    private val THUMB_REGEX =
      Regex("data-src=\"https://supercdn\\.site/galleries/\\d+/\\d+t\\.webp\"")
    private val PAGES_REGEX = Regex("pages_num\">(\\d+)")
    private val INFO_BLOCK_REGEX =
      Regex(
        "<span class=\"tags_text\">([^<]+)</span>(.*?)</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val INFO_LINK_REGEX =
      Regex(
        "href=\"/(?:tag|artist|group|parody|character|language|category)" +
          "/[^\"]+\" class=\"tag\">([^<]+?)\\s*<span"
      )
  }
}
