package com.example.data.remote.adult

import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.TitleNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import org.jsoup.Jsoup

/**
 * Channel / creator support for [SexVideoApiClient] (fix199
 * work8), split out like SexVideoApiClientSources.kt so each
 * file stays under the single-file push size cap.
 *
 * Vocabulary: each source's own channel index page, fetched in
 * parallel once and cached for the session
 * ([AdultChannelVocabularyCache]); the filter search then runs
 * locally over the cached list, like the animation vocabulary.
 * Live-probed 2026-12-10:
 *  - Pornhub /channels — 36 popular channels (index page 1).
 *  - Eporner /channels/ — the whole index, 464 channels.
 *  - FreePornVideos — no channel index; its studio networks
 *    (14, linked from /models/) are the channel dimension, and
 *    /networks/<slug>/ is the proven Brazzers listing shape.
 *  - xHamster /channels — ~1,200 channels embedded as
 *    channelModel JSON on the index page itself.
 *  - PornTrex /channels/ — 101 channels.
 *  - Thumbzilla /channels/ — 40 channels.
 *  - Tube8 — no channel index (404); /pornstars/ (21+) is its
 *    creator dimension, /pornstar/<slug>/ the listing.
 *  - TNAFlix /channels — 32 ranked channels on the index.
 * RedTube (category "channels" only, no studio listing),
 * HQPorner (403 to every probe route), XVideos/XNXX (profile
 * videos JS-loaded, no server listing) and YouJizz (pornstars
 * by letter, listing unproven) are deliberately NOT faked
 * here — see the work8 report for the exact plan per source.
 *
 * Selection: a picked channel fetches that channel's own
 * listing page (never a keyword search for its name), parsed
 * with the same card parser as the source's search page, so
 * results are restricted to the channel exactly. Several
 * picked channels union (OR), across sources too.
 */

internal data class ChannelIndex(
  val source: SexVideoSource,
  val kind: String,
  val indexUrl: String,
  val hrefMarker: String,
  val sourceLabel: String,
)

// fix203: named so the background index growth (ChannelSuggest)
// pages the same indexes with the same parser. Declared before
// CHANNEL_INDEXES: top-level vals initialize in file order.
internal val TUBE8_INDEX =
  ChannelIndex(
    SexVideoSource.TUBE8, "pornstar",
    "https://www.tube8.com/pornstars/", "/pornstar/", "Tube8",
  )

internal val TNAFLIX_INDEX =
  ChannelIndex(
    SexVideoSource.TNAFLIX, "channel",
    "https://www.tnaflix.com/channels", "/channel/", "TNAFlix",
  )

private val CHANNEL_INDEXES =
  listOf(
    ChannelIndex(
      SexVideoSource.PORNHUB, "channel",
      "https://www.pornhub.com/channels", "/channels/", "Pornhub",
    ),
    ChannelIndex(
      SexVideoSource.EPORNER, "channel",
      "https://www.eporner.com/channels/", "/channel/", "Eporner",
    ),
    ChannelIndex(
      SexVideoSource.FREEPORNVIDEOS, "network",
      "https://www.freepornvideos.xxx/models/", "/networks/",
      "FreePornVideos",
    ),
    ChannelIndex(
      SexVideoSource.PORNTREX, "channel",
      "https://www.porntrex.com/channels/", "/channels/",
      "PornTrex",
    ),
    ChannelIndex(
      SexVideoSource.THUMBZILLA, "channel",
      "https://www.thumbzilla.com/channels/", "/channel/",
      "Thumbzilla",
    ),
    TUBE8_INDEX,
    TNAFLIX_INDEX,
  )

/** Whole sex-video channel vocabulary (cached, parallel). */
suspend fun SexVideoApiClient.fetchChannelVocabulary():
  List<AdultChannelOption> {
  AdultChannelVocabularyCache.get("sex")?.let { return it }
  val lists =
    coroutineScope {
      val jobs =
        CHANNEL_INDEXES.map { index ->
          async {
            try {
              withTimeoutOrNull(
                SexVideoApiClient.SOURCE_TIMEOUT_MS,
              ) {
                parseChannelIndex(index, fetchText(index.indexUrl))
              } ?: emptyList()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              emptyList()
            }
          }
        } +
          async {
            try {
              withTimeoutOrNull(
                SexVideoApiClient.SOURCE_TIMEOUT_MS,
              ) {
                parseXHamsterChannelIndex(
                  fetchText("https://xhamster.com/channels"),
                )
              } ?: emptyList()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              emptyList()
            }
          } +
          // fix203: RedTube's whole star vocabulary in one
          // Stars-API fetch (23.5k names), searched locally.
          async {
            try {
              withTimeoutOrNull(
                SexVideoApiClient.SOURCE_TIMEOUT_MS,
              ) {
                fetchRedTubeStars()
              } ?: emptyList()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              emptyList()
            }
          }
      jobs.awaitAll()
    }
  val options = AdultChannels.clean(lists.flatten())
  AdultChannelVocabularyCache.put("sex", options)
  // fix203: the paginated indexes (Tube8/TNAFlix) keep growing
  // in the background; the sheet never waits on them.
  startSexChannelIndexGrowth()
  return AdultChannelVocabularyCache.get("sex") ?: options
}

internal fun parseChannelIndex(
  index: ChannelIndex,
  html: String,
): List<AdultChannelOption> {
  val doc = Jsoup.parse(html)
  val bySlug = LinkedHashMap<String, AdultChannelOption>()
  for (link in doc.select("a[href]")) {
    val href = link.attr("href").trim()
    val markerAt = href.indexOf(index.hrefMarker)
    if (markerAt < 0) continue
    val slug =
      href.substring(markerAt + index.hrefMarker.length)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .trim()
        .lowercase()
    // Pagination segments and nav links are not channels.
    if (slug.isBlank() || slug.all { it.isDigit() }) continue
    if (!slug.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
      continue
    }
    var label = AdultChannels.cleanLabel(link.text())
    if (label.isBlank() || label.contains("-->") ||
      label.length < 2
    ) {
      label = AdultChannels.prettifySlug(slug)
    }
    val option =
      AdultChannels.sexOption(
        source = index.source,
        kind = index.kind,
        slug = slug,
        label = label,
        sourceLabel = index.sourceLabel,
      )
    val existing = bySlug[slug]
    // Index pages link each channel twice (thumb + name); keep
    // the real name over a prettified slug / junk label.
    if (existing == null ||
      (existing.label == AdultChannels.prettifySlug(slug) &&
        label != existing.label)
    ) {
      bySlug[slug] = option
    }
  }
  return bySlug.values.toList()
}

private fun parseXHamsterChannelIndex(
  html: String,
): List<AdultChannelOption> {
  val pattern =
    Regex(
      "\"modelName\":\"channelModel\",\"id\":[0-9]+," +
        "\"name\":\"([^\"]+)\".*?" +
        "\"url\":\"https://xhamster.com/channels/([a-z0-9-]+)\"",
    )
  val bySlug = LinkedHashMap<String, AdultChannelOption>()
  for (match in pattern.findAll(html)) {
    val label = AdultChannels.cleanLabel(match.groupValues[1])
    val slug = match.groupValues[2]
    if (label.isBlank() || slug.all { it.isDigit() }) continue
    bySlug.getOrPut(slug) {
      AdultChannels.sexOption(
        source = SexVideoSource.XHAMSTER,
        kind = "channel",
        slug = slug,
        label = label,
        sourceLabel = "xHamster",
      )
    }
  }
  return bySlug.values.toList()
}

/**
 * One page of one channel's own listing. Raw page (the caller
 * applies query/genre/country checks and judges hasMore on
 * it). Unsupported source/kind -> empty, never faked.
 */
suspend fun SexVideoApiClient.fetchChannelPage(
  option: AdultChannelOption,
  page: Int,
): List<SexVideoItem> {
  val slug = option.slug
  val safePage = page.coerceAtLeast(1)
  return when (option.sexVideoSource) {
    SexVideoSource.PORNHUB ->
      // fix203: model profiles list at /model/<slug>/videos,
      // channels at /channels/<slug>/videos; the gate/302/lite
      // bot responses retry instead of reading as empty.
      fetchPornhubText(
        if (option.kind == "model") {
          "https://www.pornhub.com/model/$slug/videos" +
            "?page=$safePage"
        } else {
          "https://www.pornhub.com/channels/$slug/videos" +
            "?page=$safePage"
        },
      )?.let { parsePornhubChannelCards(it) } ?: emptyList()
    SexVideoSource.REDTUBE ->
      parseRedTubeStarCards(
        fetchText(
          "https://www.redtube.com/pornstar/$slug" +
            if (safePage > 1) "?page=$safePage" else "",
        ),
      )
    SexVideoSource.YOUJIZZ ->
      parseYouJizzCards(
        fetchText(
          "https://www.youjizz.com/search/$slug-$safePage.html",
        ),
      )
    SexVideoSource.EPORNER ->
      parseEpornerAnimationCards(
        fetchText(
          if (option.kind == "pornstar") {
            if (safePage <= 1) {
              "https://www.eporner.com/pornstar/$slug/"
            } else {
              "https://www.eporner.com/pornstar/$slug/$safePage/"
            }
          } else if (safePage <= 1) {
            "https://www.eporner.com/channel/$slug/"
          } else {
            "https://www.eporner.com/channel/$slug/$safePage/"
          },
        ),
      )
    SexVideoSource.FREEPORNVIDEOS ->
      parseFreePornVideosCards(
        fetchText(
          if (safePage <= 1) {
            "https://www.freepornvideos.xxx/networks/$slug/"
          } else {
            "https://www.freepornvideos.xxx/networks/$slug/" +
              "$safePage/"
          },
        ),
      )
    SexVideoSource.XHAMSTER ->
      parseXHamsterObjects(
        fetchText(
          when (option.kind) {
            "pornstar" ->
              "https://xhamster.com/pornstars/$slug" +
                if (safePage > 1) "/$safePage" else ""
            "creator" ->
              "https://xhamster.com/creators/$slug" +
                if (safePage > 1) "/$safePage" else ""
            else ->
              "https://xhamster.com/channels/$slug" +
                if (safePage > 1) "/$safePage" else ""
          },
        ),
      )
    SexVideoSource.PORNTREX ->
      // Verified live 2026-12-10: channel listing is one big
      // page (no paging); model listing pages at
      // /models/<slug>/<n>/ with fresh cards.
      if (option.kind == "model") {
        parsePornTrexCards(
          fetchText(
            if (safePage <= 1) {
              "https://www.porntrex.com/models/$slug/"
            } else {
              "https://www.porntrex.com/models/$slug/$safePage/"
            },
          ),
        )
      } else if (safePage > 1) {
        emptyList()
      } else {
        parsePornTrexCards(
          fetchText("https://www.porntrex.com/channels/$slug/"),
        )
      }
    SexVideoSource.THUMBZILLA ->
      parseThumbzillaCards(
        fetchText(
          "https://www.thumbzilla.com/channel/$slug/" +
            "?page=$safePage",
        ),
      )
    SexVideoSource.TUBE8 ->
      parseTube8Cards(
        fetchText(
          if (option.kind == "channel") {
            "https://www.tube8.com/channel/$slug/?page=$safePage"
          } else {
            "https://www.tube8.com/pornstar/$slug/?page=$safePage"
          },
        ),
      )
    SexVideoSource.TNAFLIX ->
      parseTnaFlixCards(
        fetchText(
          "https://www.tnaflix.com/channel/$slug?page=$safePage",
        ),
      )
    SexVideoSource.XVIDEOS ->
      // Live-probed: pornstar/model pages carry the latest 8
      // server cards, no server paging — page 2+ honestly
      // empty. Channel/uploader listings are JS-loaded.
      if (safePage > 1) {
        emptyList()
      } else {
        parseXVideosCards(
          fetchText(
            if (option.kind == "model") {
              "https://www.xvideos.com/models/$slug"
            } else {
              "https://www.xvideos.com/pornstars/$slug"
            },
          ),
          SexVideoSource.XVIDEOS,
        )
      }
    else -> emptyList()
  }
}

/**
 * Pornhub channel/model listing cards (fix203, live-probed
 * 2026-12-10): `li.pcVideoListItem[data-video-vkey]` inside the
 * scoped container (`ul#showAllChanelVideos` channel,
 * `ul#mostRecentVideosSection` model — header menus carry
 * unrelated premium cards, so the scope matters). The old
 * `div.title a` pattern matches zero cards on today's markup.
 * fix211: thumbs come from the card img / a[data-poster]
 * (signed pix-fl / pix-cdn77 /plain/ transforms). They were
 * left null because unsigned /plain/ 403s, but live-probed
 * 2026-12-11 the signed URLs serve 200 image/jpeg, and
 * pix-cdn77 needs a pornhub Referer, which CoilImageConfig
 * now sends for phncdn hosts. Black posters on Amin's phone
 * were this null, not a load failure.
 */
private fun SexVideoApiClient.parsePornhubChannelCards(
  html: String,
): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val scope =
    doc.selectFirst(
      "ul#showAllChanelVideos, ul#mostRecentVideosSection, " +
        "ul#modelMostRecentVideosSection, ul#videoSearchResult",
    ) ?: doc.body()
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (card in scope.select("li.pcVideoListItem")) {
    val link =
      card.selectFirst("a[href*=viewkey=]") ?: continue
    val href = link.attr("href").trim()
    val viewkey =
      card.attr("data-video-vkey").trim().takeIf { it.isNotBlank() }
        ?: href.substringAfter("viewkey=", "")
          .substringBefore('&')
          .substringBefore('#')
          .trim()
    // fix208: the real title lives on the titled viewkey
    // link first, then span.title, then the thumb alt — the
    // first viewkey link is often the thumb (no title, empty
    // text), which dropped or weakened real cards.
    val title =
      card.selectFirst("a[href*=viewkey=][title]")
        ?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
        ?: card.selectFirst("span.title a")?.let { titleLink ->
          titleLink.attr("title").trim()
            .ifBlank { titleLink.text().trim() }
        }?.takeIf { it.isNotBlank() }
        ?: card.selectFirst("img[alt]")?.attr("alt")?.trim()
          ?.takeIf { it.isNotBlank() }
        ?: link.attr("title").trim().takeIf { it.isNotBlank() }
        ?: link.text().trim()
    if (viewkey.isBlank() || title.isBlank()) continue
    val pageUrl =
      "https://www.pornhub.com/view_video.php?viewkey=$viewkey"
    val durationText =
      card.selectFirst("var.duration")?.text().orEmpty()
    val viewsText =
      card.selectFirst("span.views var")?.text()
        ?: card.selectFirst("span.views")?.text().orEmpty()
    // fix208: relative age + uploader, when the card carries
    // them (var.added / .usernameWrap a). The uploader rides
    // in tags — the item has no uploader field, and the name
    // then also matches the client-side query filter.
    val addedText =
      card.selectFirst("var.added")?.text().orEmpty()
    val uploader =
      card.selectFirst(".usernameWrap a")?.text()?.trim()
        ?.takeIf { it.isNotBlank() }
    // fix211: poster from the thumb img, else the preview
    // link's data-poster (same signed transform URL).
    // fix218: first VALID wins — an unsigned /plain/ src
    // ahead of the signed data-poster used to ship black.
    val thumb =
      firstValidThumb(
        card.selectFirst("img.videoThumb")?.attr("src"),
        card.selectFirst("img[data-src]")?.attr("data-src"),
        card.selectFirst("a[data-poster]")?.attr("data-poster"),
        card.selectFirst("img[src]")?.attr("src"),
      )
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.PORNHUB,
        rawId = viewkey,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = parseCompactCount(viewsText),
        ratingPercent = null,
        publishedAtUnix = parsePornhubAdded(addedText),
        tags = listOfNotNull(uploader),
      )
    }
  }
  return byUrl.values.toList()
}

/**
 * Channel-mode search: fetch every picked channel's listing
 * page in parallel and union them. Query / genres / countries
 * still apply client-side (title + tags where the source
 * carries them) — a channel page has no server-side keyword,
 * and dropping the other filters silently would be worse.
 * hasMore is judged on the RAW channel pages, like search.
 */
suspend fun SexVideoApiClient.searchChannelVideos(
  query: String,
  genres: Set<String>,
  countries: Set<String>,
  channels: Set<AdultChannelOption>,
  page: Int,
  sources: Set<SexVideoSource>,
  onPartial: ((SexVideoPage) -> Unit)?,
  onTitlesUpdated: ((List<SexVideoItem>) -> Unit)?,
): NetworkResult<SexVideoPage> {
  return try {
    val picked =
      channels.filter {
        sources.isEmpty() || it.sexVideoSource in sources
      }
    if (picked.isEmpty()) {
      return NetworkResult.Success(
        SexVideoPage(items = emptyList(), hasMore = false),
      )
    }
    val genreList =
      genres.mapNotNull { SexVideoGenres.GENRE_BY_KEY[it] }
    // fix209 workA: count listing failures (404/403/timeout =
    // banned, removed or unreachable channel). They used to
    // read as an empty channel, i.e. "no results".
    val failedChannels = AtomicInteger(0)
    val rawPerChannel =
      coroutineScope {
        picked.map { channel ->
          async {
            try {
              withTimeoutOrNull(
                SexVideoApiClient.SOURCE_TIMEOUT_MS,
              ) {
                fetchChannelPage(channel, page)
              } ?: run {
                failedChannels.incrementAndGet()
                emptyList()
              }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              failedChannels.incrementAndGet()
              emptyList()
            }
          }
        }.awaitAll()
      }
    // Every picked channel failed and no raw card landed:
    // honest channel-unavailable error, not an empty success.
    // A listing that loads with zero cards stays an honest
    // empty (the UI words it as a channel empty state).
    if (rawPerChannel.all { it.isEmpty() } &&
      failedChannels.get() >= picked.size
    ) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable(),
      )
    }
    val merged =
      mergeChannelPage(rawPerChannel, query, genreList, countries)
    onPartial?.invoke(merged)
    NetworkResult.Success(
      merged.copy(
        items = strengthenTitles(merged.items, onTitlesUpdated),
      ),
    )
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

private fun SexVideoApiClient.mergeChannelPage(
  rawPerChannel: List<List<SexVideoItem>>,
  query: String,
  genres: List<SexVideoGenre>,
  countries: Set<String>,
): SexVideoPage {
  val hasMore = rawPerChannel.any { it.isNotEmpty() }
  val queryTokens =
    query.lowercase().split(' ').filter { it.length >= 2 }
  val kept =
    rawPerChannel.flatten().filter { item ->
      val haystack =
        (item.title + " " + item.tags.joinToString(" "))
          .lowercase()
      val queryOk =
        queryTokens.isEmpty() ||
          queryTokens.all { it in haystack }
      val genresOk =
        genres.all { genre ->
          genre.key in haystack || genre.label.lowercase() in haystack
        }
      val countriesOk =
        countries.isEmpty() ||
          countries.any { it.lowercase() in haystack }
      queryOk && genresOk && countriesOk
    }
  val deduped = kept.distinctBy { it.pageUrl }
  val merged =
    if (query.isBlank()) {
      deduped.sortedByDescending { it.views }
    } else {
      // fix236: typed channel search = relevance, then fresh.
      TitleNormalizer.rankByRelevanceThenFreshness(
        deduped.sortedByDescending { it.views },
        score = { TitleNormalizer.score(query, it.title) },
        dateEpochSec = { it.publishedAtUnix },
      )
    }
  return SexVideoPage(
    items = cheapTitles(merged, kept.map { it.title }),
    hasMore = hasMore,
  )
}

/** "2 days ago" / "1 week ago" / "just now" -> unix seconds. */
private fun parsePornhubAdded(raw: String): Long? {
  val text = raw.trim().lowercase()
  if (text.isBlank()) return null
  val now = System.currentTimeMillis() / 1000L
  if ("just now" in text || "moments ago" in text) return now
  val amount =
    text.split(' ').firstOrNull()?.toLongOrNull() ?: return null
  val unitSeconds =
    when {
      "minute" in text -> 60L
      "hour" in text -> 3_600L
      "day" in text -> 86_400L
      "week" in text -> 604_800L
      "month" in text -> 2_592_000L
      "year" in text -> 31_536_000L
      else -> return null
    }
  return now - amount * unitSeconds
}
