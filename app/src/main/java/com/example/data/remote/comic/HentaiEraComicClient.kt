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
 * 1.0.73: hentaiera.com — nhentai-catalogue mirror, HTML only,
 * live-verified through the adult proxy in this round's probe.
 *
 * Details live at `/gallery/<id>/` (not `/g/`), search is
 * `/search/?key=<text>` and its sort parameter is ignored
 * (probed — popular order is honestly not served). English
 * browse is the `translated` language route. Genre vocabulary
 * from `/tags/popular/` (labels derived from the slugs, the
 * page itself shows covers only).
 *
 * Covers/pages on m<N>.hentaiera.com (jpg or webp; thumbnail
 * `<N>t.<ext>`, full `<N>.<ext>` — fix267: the extension is
 * read from the page, never assumed jpg). Research saw page
 * images time out without a
 * Referer; this round's probe loaded them both ways through
 * the proxy, and Coil sends no Referer — if that regresses,
 * this source's pages are the first place to look.
 */
class HentaiEraComicClient(
  okHttpClient: OkHttpClient,
) : NhentaiCloneClient(okHttpClient) {

  override val kind: ComicSourceKind = ComicSourceKind.HENTAIERA
  override val base: String = "https://hentaiera.com"
  override val searchParam: String = "key"
  override val englishSlug: String = "translated"
  override val popularSupported: Boolean = false
  override val popularWithQuery: Boolean = false
  override val genreVocabUrl: String = "$base/tags/popular/"

  override fun genreSlugOf(filters: ComicFilters): String? =
    filters.genres.firstOrNull()?.hentaiEraSlug

  override fun genreOption(slug: String, label: String): ComicGenreOption =
    ComicGenreOption(key = "hentaiera:$slug", label = label, hentaiEraSlug = slug)

  override fun detailsUrl(sourceKey: String): String =
    "$base/gallery/${comicEncode(sourceKey)}/"

  override fun parseCards(html: String): List<Card> {
    val cards = ArrayList<Card>()
    val seen = HashSet<String>()
    for (match in CARD_REGEX.findAll(html)) {
      val id = match.groupValues[2]
      if (!seen.add(id)) continue
      val title = comicDecodeEntities(match.groupValues[4]).trim()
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
                comicDecodeEntities(match.groupValues[3]).trim()
                  .takeIf { it.isNotBlank() },
              type = type,
              country = country,
              status = ComicStatus.COMPLETED,
              pageCount = match.groupValues[6].toIntOrNull(),
            ),
          language = match.groupValues[5].trim().lowercase()
            .takeIf { it.isNotBlank() },
        )
      )
    }
    return cards
  }

  override fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val title = comicFirstGroup(html, H1_REGEX).orEmpty()
    val cover = comicFirstGroup(html, COVER_REGEX)
    val info = parseInfoBlocks(html)
    val pageCount =
      comicFirstGroup(html, PAGES_REGEX)?.toIntOrNull()
        ?: THUMB_REGEX.findAll(html).count().takeIf { it > 0 }
        ?: 0
    val pageBaseMatch = PAGE_BASE_REGEX.find(html)
    val pageBase =
      pageBaseMatch?.groupValues?.getOrNull(1)?.let { "$it/" }.orEmpty()
    // fix267: real extension from the thumbnail URL (webp
    // galleries 404'd on every page when jpg was assumed).
    val pageExt =
      pageBaseMatch?.groupValues?.getOrNull(2)?.lowercase()
        ?.takeIf { it in setOf("jpg", "jpeg", "webp", "png") }
        ?: "jpg"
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
        artists = info["Artists"].orEmpty().distinct(),
        authors = info["Groups"].orEmpty().distinct(),
        language = info["Languages"]?.firstOrNull { it != "translated" }
          ?: info["Languages"]?.firstOrNull(),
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
      thumbExt = pageExt,
      fullExt = pageExt,
    )
  }

  /** Vocab page shows tag covers; the slug is the label source. */
  override fun parseGenreVocab(html: String): List<ComicGenreOption> {
    val options = ArrayList<ComicGenreOption>()
    val seen = HashSet<String>()
    for (match in VOCAB_REGEX.findAll(html)) {
      val slug = match.groupValues[1].trim()
      if (slug.isBlank() || !seen.add(slug)) continue
      options.add(genreOption(slug, slug.replace('-', ' ')))
      if (options.size >= MAX_GENRE_OPTIONS) break
    }
    return options
  }

  /** Label -> values from the galleries_info list items. */
  private fun parseInfoBlocks(html: String): Map<String, List<String>> {
    val info = LinkedHashMap<String, List<String>>()
    for (block in INFO_BLOCK_REGEX.findAll(html)) {
      val label = block.groupValues[1].trim().removeSuffix(":")
      val values =
        INFO_NAME_REGEX.findAll(block.groupValues[2])
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() }
          .toList()
      if (values.isNotEmpty()) info[label] = values
    }
    return info
  }

  companion object {
    private const val MAX_GENRE_OPTIONS = 160

    private val CARD_REGEX =
      Regex(
        "href=\"/category/([^\"/]+)/\"><h3 class=\"gallery_cat\">[^<]*</h3></a>" +
          ".{0,500}?<a href=\"/gallery/(\\d+)/\">" +
          "<img[^>]+data-src=\"([^\"]+)\"[^>]*></a>.{0,400}?" +
          "<h2 class=\"gallery_title\"><a href=\"/gallery/\\d+/\">(.+?)</a></h2>" +
          ".{0,600}?href=\"/language/([^\"/]*)/\".{0,1200}?" +
          "<span class=\"inside_p\">(\\d+)</span>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val H1_REGEX = Regex("<h1[^>]*>([^<]+)</h1>")
    private val COVER_REGEX =
      Regex(
        "(https://m\\d+\\.hentaiera\\.com/[^\"/]+/[^\"/]+/cover\\.(?:jpg|jpeg|webp|png))"
      )
    private val PAGE_BASE_REGEX =
      Regex(
        "(https://m\\d+\\.hentaiera\\.com/[^\"/]+/[^\"/]+)/\\d+t\\.(jpg|jpeg|webp|png)"
      )
    private val THUMB_REGEX =
      Regex(
        "https://m\\d+\\.hentaiera\\.com/[^\"]+/\\d+t\\.(?:jpg|jpeg|webp|png)"
      )
    private val PAGES_REGEX = Regex("(\\d+) Pages")
    private val VOCAB_REGEX = Regex("href=\"/tag/([^\"/]+)/popular/\"")
    private val INFO_BLOCK_REGEX =
      Regex(
        "<li><span class='tags_text'>([^<]+)</span>\\s*" +
          "<div class='info_tags'>(.*?)</div>\\s*</li>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val INFO_NAME_REGEX =
      Regex(
        "<span class='item_name'>(?:<div[^>]*></div>)?\\s*([^<]+)</span>"
      )
  }
}
