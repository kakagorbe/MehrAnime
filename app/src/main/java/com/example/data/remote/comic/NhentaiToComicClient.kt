package com.example.data.remote.comic

import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicCountry
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicSourceKind
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicType
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import okhttp3.OkHttpClient

/**
 * 1.0.73: nhentai.to — nhentai mirror with the classic nhentai
 * markup, HTML only, live-verified through the adult proxy in
 * this round's probe.
 *
 * The home page is a landing page with no galleries, so browse
 * starts at the language route; search is `/search/?q=<text>`
 * and its sort parameter is ignored by the site (probed —
 * popular order is honestly not served). No popular-tags page
 * exists; genre slugs come from the repository merge.
 *
 * Cards carry no category/language marker, so type/country/
 * language leftovers cannot be filtered client-side here — the
 * route choice (language/category browse) carries those
 * dimensions, and search results keep the site's own relevance
 * order. Covers/pages on supercdn.site (jpg; lazy cards hide
 * the cover in a data-fallbacks list, read from there).
 */
class NhentaiToComicClient(
  okHttpClient: OkHttpClient,
) : NhentaiCloneClient(okHttpClient) {

  override val kind: ComicSourceKind = ComicSourceKind.NHENTAI_TO
  override val base: String = "https://nhentai.to"
  override val searchParam: String = "q"
  override val englishSlug: String = "english"
  override val popularSupported: Boolean = false
  override val popularWithQuery: Boolean = false
  override val genreVocabUrl: String? = null

  override fun genreSlugOf(filters: ComicFilters): String? =
    filters.genres.firstOrNull()?.nhentaiToSlug

  override fun genreOption(slug: String, label: String): ComicGenreOption =
    ComicGenreOption(key = "nhentai-to:$slug", label = label, nhentaiToSlug = slug)

  override fun detailsUrl(sourceKey: String): String =
    "$base/g/${comicEncode(sourceKey)}/"

  override fun parseCards(html: String): List<Card> {
    val cards = ArrayList<Card>()
    val seen = HashSet<String>()
    for (match in CARD_REGEX.findAll(html)) {
      val id = match.groupValues[1]
      if (!seen.add(id)) continue
      val title = comicDecodeEntities(match.groupValues[4]).trim()
      if (title.isBlank()) continue
      // Eager cards carry src=, lazy ones only the fallbacks
      // list (JSON-escaped); both name the same supercdn thumb.
      val cover =
        match.groupValues[3].takeIf { it.isNotBlank() }
          ?: comicDecodeEntities(match.groupValues[2])
            .replace("\\/", "/")
            .let { FALLBACK_COVER_REGEX.find(it)?.groupValues?.getOrNull(1) }
      cards.add(
        Card(
          summary =
            ComicSummary(
              id = comicIdOf(kind, id),
              source = kind,
              sourceKey = id,
              title = title,
              coverUrl = cover,
              // No category marker on the card; the browse route
              // already scoped the dimension and search results
              // are overwhelmingly doujinshi/manga.
              type = ComicType.MANGA,
              country = ComicCountry.JAPAN,
              status = ComicStatus.COMPLETED,
            ),
          language = null,
          categoryKnown = false,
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
      info["Pages"]?.firstOrNull()?.toIntOrNull()
        ?: THUMB_REGEX.findAll(html).map { it.groupValues[1] }.distinct().count()
          .takeIf { it > 0 }
        ?: 0
    val pageBase =
      comicFirstGroup(html, PAGE_BASE_REGEX)?.let { "$it/" }.orEmpty()
    val uploaded =
      comicFirstGroup(html, TIME_REGEX)?.let { parseIso(it) }
    val (type, country) =
      typeCountryOf(info["Categories"]?.firstOrNull().orEmpty())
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
        updatedAtEpochSec = uploaded,
      )
    val details =
      ComicDetails(
        summary = summary,
        alternateTitle = alternate?.takeIf { it != title },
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
              publishedAtEpochSec = uploaded,
              pageCount = summary.pageCount,
            )
          ),
      )
    return ParsedDetails(
      details = details,
      pageBaseUrl = pageBase,
      pageCount = pageCount,
      thumbExt = "jpg",
      fullExt = "jpg",
    )
  }

  /** Label -> values from the classic tag-container blocks. */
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

  /** "2022-11-24T08:58:51+00:00" -> epoch seconds. */
  private fun parseIso(value: String): Long? {
    val clean = value.trim()
    if (clean.length < 19) return null
    return try {
      val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean.substring(0, 19))?.time?.div(1000L)
    } catch (_: Exception) {
      null
    }
  }

  companion object {
    private val CARD_REGEX =
      Regex(
        "<div class=\"gallery\"[^>]*>\\s*<a href=\"/g/(\\d+)/\" class=\"cover\">" +
          ".{0,1200}?<img[^>]+(?:data-fallbacks=\"([^\"]+)\"[^>]*src=\"[^\"]*\"|" +
          "src=\"(https://supercdn\\.site/[^\"]+)\").{0,600}?" +
          "<div class=\"caption\">(.+?)</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val FALLBACK_COVER_REGEX =
      Regex("(https://supercdn\\.site/galleries/\\d+/thumb\\.(?:jpg|webp))")
    private val H1_REGEX = Regex("<h1[^>]*>([^<]+)</h1>")
    private val H2_REGEX = Regex("<h2[^>]*>([^<]+)</h2>")
    private val COVER_REGEX =
      Regex("(https://supercdn\\.site/galleries/\\d+/cover\\.jpg)")
    private val PAGE_BASE_REGEX =
      Regex("(https://supercdn\\.site/galleries/\\d+)/\\d+t\\.jpg")
    private val THUMB_REGEX =
      Regex("supercdn\\.site/galleries/\\d+/(\\d+)t\\.jpg")
    private val TIME_REGEX = Regex("<time datetime=\"([^\"]+)\"")
    private val INFO_BLOCK_REGEX =
      Regex(
        "<div class=\"tag-container field-name ?\">\\s*([^<]+?)\\s*" +
          "<span class=\"tags\">(.*?)</span>\\s*</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val INFO_NAME_REGEX =
      Regex("<span class=\"name\">([^<]+)</span>")
  }
}
