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
 * 1.0.73: nhentai.xxx — nhentai clone, HTML only, live-verified
 * through the adult proxy in this round's probe.
 *
 * Search is `/search/?key=<text>` with a real `&sort=popular`
 * order (probed); browse routes are the shared clone ones.
 * Genre vocabulary comes from its `/tags/popular/` page. Cards
 * carry numeric data-languages/data-categories (1 = english,
 * 5 = western — verified against the language/category browse
 * pages; other language ids are simply "not english" here, the
 * japanese dimension rides its browse route).
 *
 * Covers/pages on i5.nhentaimg.com: thumbnail `<N>t.jpg`, full
 * page `<N>.webp` (jpg 404s — probed). The hashed media path is
 * read from the details HTML, never derived.
 */
class NhentaiXxxComicClient(
  okHttpClient: OkHttpClient,
) : NhentaiCloneClient(okHttpClient) {

  override val kind: ComicSourceKind = ComicSourceKind.NHENTAI_XXX
  override val base: String = "https://nhentai.xxx"
  override val searchParam: String = "key"
  override val englishSlug: String = "english"
  override val popularSupported: Boolean = true
  override val popularWithQuery: Boolean = true
  override val genreVocabUrl: String = "$base/tags/popular/"

  override fun genreSlugOf(filters: ComicFilters): String? =
    filters.genres.firstOrNull()?.nhentaiXxxSlug

  override fun genreOption(slug: String, label: String): ComicGenreOption =
    ComicGenreOption(key = "nhentai-xxx:$slug", label = label, nhentaiXxxSlug = slug)

  override fun popularUrl(filters: ComicFilters, page: Int): String {
    val query = filters.query.trim().ifBlank { "english" }
    return "$base/search/?key=${comicEncode(query)}&sort=popular" +
      if (page > 1) "&page=$page" else ""
  }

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
      val western = match.groupValues[2] == "5"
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
              type = if (western) ComicType.COMIC else ComicType.MANGA,
              country = if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
              status = ComicStatus.COMPLETED,
            ),
          language = if (match.groupValues[1] == "1") "english" else "other",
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
    val uploaded =
      comicFirstGroup(html, TIME_REGEX)?.let { parseIso(it) }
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
      fullExt = "webp",
    )
  }

  /** Label -> values from the single-quoted info list items. */
  private fun parseInfoBlocks(html: String): Map<String, List<String>> {
    val info = LinkedHashMap<String, List<String>>()
    for (block in INFO_BLOCK_REGEX.findAll(html)) {
      val label = block.groupValues[1].trim().removeSuffix(":")
      val values =
        INFO_NAME_REGEX.findAll(block.groupValues[2])
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() && it.toIntOrNull() == null }
          .toList()
      if (values.isNotEmpty()) info[label] = values
    }
    return info
  }

  /** "2026-12-07T05:52:19Z" -> epoch seconds. */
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
        "<div class=\"gallery_item\"[^>]*data-languages=\"(\\d+)\"" +
          "[^>]*data-categories=\"(\\d+)\"[^>]*>\\s*" +
          "<a href=\"/g/(\\d+)/\"[^>]*>.{0,500}?" +
          "<img[^>]+data-src=\"([^\"]+)\".{0,300}?" +
          "<div class=\"caption\">(.+?)</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val H1_REGEX = Regex("<h1[^>]*>([^<]+)</h1>")
    private val H2_REGEX = Regex("<h2[^>]*>([^<]+)</h2>")
    private val COVER_REGEX =
      Regex("(https://i\\d+\\.nhentaimg\\.com/[^\"/]+/[^\"/]+/cover\\.jpg)")
    private val PAGE_BASE_REGEX =
      Regex("(https://i\\d+\\.nhentaimg\\.com/[^\"/]+/[^\"/]+)/\\d+t\\.jpg")
    private val THUMB_REGEX =
      Regex("data-src=\"https://i\\d+\\.nhentaimg\\.com/[^\"]+/\\d+t\\.jpg\"")
    private val PAGES_REGEX =
      Regex("tag_name pages\">(\\d+)</span>")
    private val TIME_REGEX = Regex("data-utc=\"([^\"]+)\"")
    private val INFO_BLOCK_REGEX =
      Regex(
        "<li[^>]*>\\s*<span class=['\"]text['\"]>([^<]+)</span>(.*?)</li>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val INFO_NAME_REGEX =
      Regex("<span class='tag_name[^']*'>([^<]+)</span>")
  }
}
