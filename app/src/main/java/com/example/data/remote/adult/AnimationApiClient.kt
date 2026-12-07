package com.example.data.remote.adult

import android.util.Base64
import com.example.data.remote.common.AdultProxyHosts
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.normalizeQualityLabel
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** 1.0.83: animation styles selectable in the hentai genre filter. */
enum class AnimationStyle(val key: String) {
  THREE_D("animation:3d"),
  MMD("animation:mmd"),
  TWO_D("animation:2d"),
  SFM("animation:sfm"),
  BLENDER("animation:blender"),
  GAME_PARODY("animation:game-parody"),
}

/**
 * 1.0.83: synthetic hentai-search genre keys for animation. The
 * colon form cannot collide with a real Hanime tag. Selecting the
 * plain animation key or any style routes the hentai tab to the
 * animation sources; ordinary Hanime genres selected beside them
 * stay required tags on the animation items (verified from detail
 * tags), never a silently ignored filter.
 */
object AnimationGenres {
  const val ANIMATION = "animation"
  val STYLE_KEYS: Set<String> = AnimationStyle.entries.map { it.key }.toSet()

  fun isAnimationSelection(selected: Set<String>): Boolean =
    ANIMATION in selected || selected.any { it in STYLE_KEYS }

  fun styles(selected: Set<String>): Set<AnimationStyle> =
    AnimationStyle.entries.filter { it.key in selected }.toSet()

  fun ordinary(selected: Set<String>): Set<String> =
    selected - ANIMATION - STYLE_KEYS
}

/** One animation video/series from one animation source. */
data class AnimationItem(
  val source: StreamingSource,
  val rawId: String,
  val title: String,
  val pageUrl: String,
  val posterUrl: String?,
  val durationSeconds: Int? = null,
  val views: Long = 0L,
  val publishedAtUnix: Long? = null,
  val tags: List<String> = emptyList(),
  val episodeNumber: Int = 1,
  val description: String? = null,
)

data class AnimationPage(
  val items: List<AnimationItem>,
  val hasMore: Boolean,
)

data class AnimationDetails(
  val item: AnimationItem,
  val episodePageUrls: List<String> = emptyList(),
  val episodeTitles: List<String> = emptyList(),
)

/**
 * 1.0.83: hard blacklist for animation. List cards usually carry
 * no tags, so titles are checked in lists/search and the real
 * detail tags/categories are checked again before details or
 * playback are returned. Matching is normalised exact-phrase plus
 * whole-token stems, with elongated spellings collapsed, so
 * innocent words such as "grape" and "childhood friend" survive.
 */
internal object AnimationBlacklist {
  private val exactPhrases =
    setOf(
      "loli", "lolicon", "shota", "shotacon", "preteen", "underage",
      "child", "children", "minor", "minors", "little girl",
      "little boy", "young girl", "young boy", "school girl",
      "school boy", "schoolgirl", "schoolboy", "rape", "raped",
      "raping", "non consensual", "nonconsensual", "forced sex",
      "sexual assault", "molestation", "molest", "voyeur",
      "voyeurism", "peeping", "hidden camera", "spy cam",
      "revenge porn", "leaked", "bestiality", "zoophilia",
      "animal sex", "guro", "gore", "snuff", "necrophilia",
      "corpse", "cannibalism", "scat", "feces", "faeces",
    )
  private val stems =
    setOf(
      "loli", "lolicon", "shota", "shotacon", "preteen", "underage",
      "child", "children", "minor", "minors", "rape", "raped",
      "raping", "nonconsensual", "molestation", "voyeur",
      "voyeurism", "peeping", "leaked", "bestiality", "zoophilia",
      "guro", "gore", "snuff", "necrophilia", "scat", "feces",
      "faeces",
    )
  private val sourceNames =
    setOf(
      "rule34video", "porn3dx", "rulevid", "xvideos", "xhamster",
      "hentaigasm", "watchhentai", "hentaimama", "eporner",
      "rule34tube", "rule34 tube",
    )

  fun normalize(value: String): String {
    val out = StringBuilder(value.length)
    var lastWasSpace = true
    for (ch in value.lowercase()) {
      if (ch.isLetterOrDigit()) {
        out.append(ch)
        lastWasSpace = false
      } else if (!lastWasSpace) {
        out.append(' ')
        lastWasSpace = true
      }
    }
    return out.toString().trim()
  }

  private fun collapseRuns(value: String, minRun: Int): String {
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
      var j = i + 1
      while (j < value.length && value[j] == value[i]) j++
      val run = j - i
      if (run >= minRun && value[i].isLetter()) out.append(value[i])
      else out.append(value.substring(i, j))
      i = j
    }
    return out.toString()
  }

  fun isBlockedText(value: String): Boolean {
    val normalized = normalize(value)
    if (normalized.isBlank()) return false
    val candidates =
      setOf(
        normalized,
        collapseRuns(normalized, 3),
        collapseRuns(normalized, 2),
      )
    return candidates.any { candidate ->
      val padded = " $candidate "
      exactPhrases.any { phrase -> " $phrase " in padded } ||
        candidate.split(' ').any { it in stems }
    }
  }

  fun isBlockedTags(tags: List<String>): Boolean = tags.any { isBlockedText(it) }

  fun cleanTags(tags: List<String>): List<String> =
    tags
      .map { it.trim() }
      .filter { it.isNotBlank() && it.length <= 60 }
      .filter { normalize(it) !in sourceNames }
      .filter { !isBlockedText(it) }
      .distinctBy { normalize(it) }
}

/**
 * 1.0.83: animation sources merged into one newest-first list.
 * Dedicated sources (rule34video, porn3dx, rulevid), the
 * animation-tag feeds of XVideos/xHamster, and genre 3D of the
 * current hentai sources (Hentaigasm, WatchHentai, HentaiMama).
 * 1.0.84: Eporner (animation-tag feed only, xhr player path)
 * and rule34.tube (dedicated KVS source, license_code hash
 * decode) join — both playback paths proved live through the
 * proxy 2026-12-07. Eporner keeps its real-film identity
 * (StreamingSource.EPORNER) with the same separate-mode
 * isolation as XVideos/xHamster; rule34.tube is RULE34TUBE.
 *
 * Every source is failure-isolated and time-capped; one dead
 * source contributes nothing instead of failing the row/search.
 * All traffic uses the shared streaming client, whose proxy
 * selector routes the registered adult hosts through the adult
 * proxy chain — there is no direct fallback here.
 */
class AnimationApiClient(
  private val okHttpClient: OkHttpClient,
  private val sexVideo: SexVideoApiClient? = null,
  private val hentaigasm: HentaigasmApiClient? = null,
  private val watchHentai: WatchHentaiApiClient? = null,
  private val hentaiMama: HentaiMamaApiClient? = null,
) {
  private data class SourcePage(
    val items: List<AnimationItem>,
    val rawCount: Int,
    val hasMore: Boolean,
    val servedStyles: Set<AnimationStyle> = emptySet(),
    val failed: Boolean = false,
  )

  suspend fun fetchFeed(page: Int): NetworkResult<AnimationPage> =
    fetchPage(query = "", styles = emptySet(), ordinary = emptySet(), page = page)

  suspend fun search(
    query: String,
    selectedGenres: Set<String>,
    page: Int,
  ): NetworkResult<AnimationPage> =
    fetchPage(
      query = query.trim(),
      styles = AnimationGenres.styles(selectedGenres),
      ordinary = AnimationGenres.ordinary(selectedGenres),
      page = page,
    )

  private suspend fun fetchPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): NetworkResult<AnimationPage> {
    return try {
      val safePage = page.coerceAtLeast(1)
      val pages =
        coroutineScope {
          listOf(
            async { capped { rule34VideoPage(query, styles, ordinary, safePage) } },
            async { capped { porn3dxPage(query, styles, ordinary, safePage) } },
            async { capped { rulevidPage(query, styles, ordinary, safePage) } },
            async { capped { rule34TubePage(query, styles, ordinary, safePage) } },
            async { capped { xVideosPage(query, styles, ordinary, safePage) } },
            async { capped { xHamsterPage(query, styles, ordinary, safePage) } },
            async { capped { epornerPage(query, styles, ordinary, safePage) } },
            async { capped { hentaigasmPage(query, styles, ordinary, safePage) } },
            async { capped { watchHentaiPage(query, styles, ordinary, safePage) } },
            async { capped { hentaiMamaPage(query, styles, ordinary, safePage) } },
          ).awaitAll()
        }
      if (pages.all { it.failed }) {
        return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
      val verifiedLists =
        pages.map { sourcePage ->
          verifyCandidates(
            items = sourcePage.items,
            requiredStyles = styles - sourcePage.servedStyles,
            ordinary = ordinary,
          )
        }
      val merged = mergePages(verifiedLists, query)
      NetworkResult.Success(
        AnimationPage(
          items = merged.take(MAX_MERGED_PAGE_ITEMS),
          hasMore = pages.any { !it.failed && it.rawCount > 0 && it.hasMore },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  private suspend fun capped(block: suspend () -> SourcePage): SourcePage {
    return try {
      withTimeoutOrNull(SOURCE_TIMEOUT_MS) { block() }
        ?: SourcePage(emptyList(), 0, false, failed = true)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      SourcePage(emptyList(), 0, false, failed = true)
    }
  }

  /**
   * Styles a source could not serve server-side and ordinary
   * Hanime genres are proven from detail tags. Candidates whose
   * list tags already prove everything skip the detail fetch;
   * the rest are verified in small parallel chunks and dropped
   * when the proof is missing — never faked.
   */
  private suspend fun verifyCandidates(
    items: List<AnimationItem>,
    requiredStyles: Set<AnimationStyle>,
    ordinary: Set<String>,
  ): List<AnimationItem> {
    val clean =
      items.filter {
        !AnimationBlacklist.isBlockedText(it.title) &&
          !AnimationBlacklist.isBlockedTags(it.tags)
      }
    if (requiredStyles.isEmpty() && ordinary.isEmpty()) return clean
    val out = ArrayList<AnimationItem>()
    for (chunk in clean.take(MAX_VERIFY_CANDIDATES).chunked(VERIFY_CHUNK_SIZE)) {
      val checked =
        coroutineScope {
          chunk.map { item ->
            async {
              if (matchesRequired(item, requiredStyles, ordinary)) {
                item
              } else {
                when (val details = fetchDetails(item)) {
                  is NetworkResult.Success ->
                    details.data.item.takeIf {
                      matchesRequired(it, requiredStyles, ordinary)
                    }
                  is NetworkResult.Error -> null
                }
              }
            }
          }.awaitAll()
        }
      out.addAll(checked.filterNotNull())
    }
    return out
  }

  private fun matchesRequired(
    item: AnimationItem,
    requiredStyles: Set<AnimationStyle>,
    ordinary: Set<String>,
  ): Boolean =
    requiredStyles.all { matchesStyle(item, it) } &&
      ordinary.all { genre -> matchesOrdinaryGenre(item, genre) }

  private fun matchesStyle(item: AnimationItem, style: AnimationStyle): Boolean {
    val synonyms =
      when (style) {
        AnimationStyle.THREE_D -> listOf("3d", "3d animation", "cgi")
        AnimationStyle.MMD -> listOf("mmd", "mikumikudance")
        AnimationStyle.TWO_D -> listOf("2d", "2d animation")
        AnimationStyle.SFM -> listOf("sfm", "source filmmaker")
        AnimationStyle.BLENDER -> listOf("blender")
        AnimationStyle.GAME_PARODY ->
          listOf("parody", "game parody", "video game", "game animation")
      }
    val haystacks =
      listOf(item.title) + item.tags
    return haystacks.any { text ->
      val normalized = AnimationBlacklist.normalize(text)
      val padded = " $normalized "
      synonyms.any { synonym -> " $synonym " in padded }
    }
  }

  private fun matchesOrdinaryGenre(item: AnimationItem, genre: String): Boolean {
    val wanted = AnimationBlacklist.normalize(genre)
    if (wanted.isBlank()) return true
    return item.tags.any { tag ->
      val normalized = AnimationBlacklist.normalize(tag)
      normalized == wanted || " $wanted " in " $normalized "
    }
  }

  private fun mergePages(
    lists: List<List<AnimationItem>>,
    query: String,
  ): List<AnimationItem> {
    val roundRobin = ArrayList<AnimationItem>()
    val maxSize = lists.maxOfOrNull { it.size } ?: 0
    for (index in 0 until maxSize) {
      for (list in lists) {
        list.getOrNull(index)?.let { roundRobin.add(it) }
      }
    }
    val seenIds = HashSet<String>()
    val seenTitles = HashSet<String>()
    val deduped =
      roundRobin.filter { item ->
        val idKey =
          item.source.name + "|" +
            item.rawId.ifBlank { item.pageUrl }
        val titleKey = AnimationBlacklist.normalize(item.title)
        val idFresh = seenIds.add(idKey)
        val titleFresh = titleKey.isBlank() || seenTitles.add(titleKey)
        idFresh && titleFresh
      }
    val queryTokens = queryTokens(query)
    return if (queryTokens.isEmpty()) {
      deduped.sortedWith(
        compareByDescending<AnimationItem> {
          it.publishedAtUnix ?: Long.MIN_VALUE
        },
      )
    } else {
      deduped.sortedWith(
        compareByDescending<AnimationItem> { item ->
          val titleTokens =
            AnimationBlacklist.normalize(item.title).split(' ').toSet()
          queryTokens.count { it in titleTokens }
        }.thenByDescending { it.publishedAtUnix ?: Long.MIN_VALUE },
      )
    }
  }

  // ------------------------------------------------------------------
  // Dedicated animation sources
  // ------------------------------------------------------------------

  private suspend fun rule34VideoPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val categoryIds =
      mapOf(
        AnimationStyle.THREE_D to 199,
        AnimationStyle.TWO_D to 214,
        AnimationStyle.MMD to 92,
        AnimationStyle.BLENDER to 8610,
        AnimationStyle.SFM to 8614,
      )
    val categorySlugs =
      mapOf(
        AnimationStyle.THREE_D to "3d",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.BLENDER to "blender",
        AnimationStyle.SFM to "source-filmmaker",
      )
    val served = styles.filter { it in categoryIds }.toMutableSet()
    var searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    if (AnimationStyle.GAME_PARODY in styles) {
      searchTerms = listOf(searchTerms, "parody")
        .filter { it.isNotBlank() }.joinToString(" ").trim()
      served.add(AnimationStyle.GAME_PARODY)
    }
    val ids = styles.mapNotNull { categoryIds[it] }
    val url =
      when {
        searchTerms.isBlank() && styles.isEmpty() ->
          if (page <= 1) "$RULE34VIDEO_BASE/latest-updates/"
          else "$RULE34VIDEO_BASE/latest-updates/$page/"
        searchTerms.isBlank() && styles.size == 1 && styles.first() in categorySlugs -> {
          val slug = categorySlugs.getValue(styles.first())
          if (page <= 1) "$RULE34VIDEO_BASE/categories/$slug/"
          else "$RULE34VIDEO_BASE/categories/$slug/$page/"
        }
        searchTerms.isBlank() && ids.isNotEmpty() -> {
          val first = styles.first { it in categorySlugs }
          val slug = categorySlugs.getValue(first)
          val base =
            if (page <= 1) "$RULE34VIDEO_BASE/categories/$slug/"
            else "$RULE34VIDEO_BASE/categories/$slug/$page/"
          base + "?category_ids=all," + ids.joinToString(",")
        }
        else -> {
          val encoded = encodeQuery(searchTerms)
          val base =
            if (page <= 1) "$RULE34VIDEO_BASE/search/$encoded/"
            else "$RULE34VIDEO_BASE/search/$encoded/$page/"
          val params = ArrayList<String>()
          params.add("sort_by=post_date")
          if (ids.isNotEmpty()) {
            params.add("category_ids=all," + ids.joinToString(","))
          }
          base + "?" + params.joinToString("&")
        }
      }
    val html = fetchHtmlRetry(url, "$RULE34VIDEO_BASE/")
    val doc = Jsoup.parse(html, RULE34VIDEO_BASE)
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (card in doc.select("[data-video-card-id]")) {
      val rawId = card.attr("data-video-card-id").trim()
      val link = card.selectFirst("a[href*=/video/]") ?: continue
      val pageUrl = absoluteUrl(RULE34VIDEO_BASE, link.attr("href"))
      if (pageUrl.isBlank() || rawId.isBlank()) continue
      val title =
        firstNonBlank(
          link.attr("title"),
          card.selectFirst("img")?.attr("alt"),
          card.selectFirst(".title, .video-title, h3, h2")?.text(),
          link.text(),
        ) ?: continue
      val poster =
        firstNonBlank(
          card.selectFirst("img")?.attr("data-src"),
          card.selectFirst("img")?.attr("src"),
        )?.let { absoluteUrl(RULE34VIDEO_BASE, it) }
      val duration =
        parseDurationText(
          card.selectFirst(".time, .duration")?.text().orEmpty(),
        )
      val submitted =
        card.selectFirst("[title*=Submitted]")?.attr("title").orEmpty() +
          " " + card.text()
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.RULE34VIDEO,
          rawId = rawId,
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          durationSeconds = duration,
          publishedAtUnix = parseRelativeUnix(submitted),
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 10,
      servedStyles = served,
    )
  }

  private suspend fun porn3dxPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val tagIds =
      mapOf(
        AnimationStyle.THREE_D to 404,
        AnimationStyle.TWO_D to 5807,
        AnimationStyle.MMD to 2705,
        AnimationStyle.SFM to 1564,
        AnimationStyle.BLENDER to 535,
      )
    val served = mutableSetOf<AnimationStyle>()
    var searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    if (AnimationStyle.GAME_PARODY in styles) {
      searchTerms = listOf(searchTerms, "parody")
        .filter { it.isNotBlank() }.joinToString(" ").trim()
      served.add(AnimationStyle.GAME_PARODY)
    }
    val url =
      when {
        searchTerms.isNotBlank() ->
          "$PORN3DX_BASE/api/search/posts?q=" + encodeQuery(searchTerms) +
            "&sort=latest&type=video&page=$page"
        styles.isEmpty() ->
          "$PORN3DX_BASE/api/explore?sort=latest&type=video&page=$page"
        else -> {
          val first = styles.firstOrNull { it in tagIds }
            ?: return SourcePage(emptyList(), 0, false)
          served.add(first)
          "$PORN3DX_BASE/api/explore?tagId=" + tagIds.getValue(first) +
            "&sort=latest&type=video&page=$page"
        }
      }
    val body = fetchText(url, "$PORN3DX_BASE/")
    val root = JSONObject(body)
    val array = root.optJSONArray("items")
      ?: root.optJSONArray("posts")
      ?: root.optJSONArray("data")
    val items = ArrayList<AnimationItem>()
    if (array != null) {
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val type = obj.optString("type").trim()
        if (type.isNotBlank() && !type.equals("video", ignoreCase = true)) continue
        val id = obj.optString("id").trim()
          .ifBlank { obj.optLong("id", 0L).takeIf { it > 0 }?.toString().orEmpty() }
        val slug = obj.optString("slug").trim()
        val title = obj.optString("title").trim()
        if (id.isBlank() || slug.isBlank() || title.isBlank()) continue
        val poster =
          obj.optString("thumbnail").trim().takeIf { it.startsWith("http") }
        items.add(
          AnimationItem(
            source = StreamingSource.PORN3DX,
            rawId = id,
            title = cleanTitle(title),
            pageUrl = "$PORN3DX_BASE/post/$id/$slug",
            posterUrl = poster,
            views = obj.optLong("viewCount", 0L),
            publishedAtUnix = parsePublishedAt(obj.opt("publishedAt")),
          ),
        )
      }
    }
    return SourcePage(
      items = filterByQuery(items, query),
      rawCount = array?.length() ?: items.size,
      hasMore = root.optBoolean("hasMore", items.size >= 30),
      servedStyles = served,
    )
  }

  private suspend fun rulevidPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val categorySlugs =
      mapOf(
        AnimationStyle.THREE_D to "3d",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.SFM to "sfm",
      )
    val tagSlugs =
      mapOf(
        AnimationStyle.BLENDER to "blender",
      )
    val styleTerms =
      mapOf(
        AnimationStyle.THREE_D to "3d",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.SFM to "sfm",
        AnimationStyle.BLENDER to "blender",
        AnimationStyle.GAME_PARODY to "parody",
      )
    val searchWords =
      (listOf(query) + ordinary.toList())
        .flatMap { it.split(Regex("\\s+")) }
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
    val url =
      when {
        searchWords.isEmpty() && styles.isEmpty() ->
          if (page <= 1) "$RULEVID_BASE/latest-updates/"
          else "$RULEVID_BASE/latest-updates/$page/"
        searchWords.isEmpty() && styles.size == 1 &&
          styles.first() in categorySlugs -> {
          val slug = categorySlugs.getValue(styles.first())
          val base =
            if (page <= 1) "$RULEVID_BASE/categories/$slug/"
            else "$RULEVID_BASE/categories/$slug/$page/"
          base + "?sort_by=post_date"
        }
        searchWords.isEmpty() && styles.size == 1 &&
          styles.first() in tagSlugs -> {
          val slug = tagSlugs.getValue(styles.first())
          val base =
            if (page <= 1) "$RULEVID_BASE/tags/$slug/"
            else "$RULEVID_BASE/tags/$slug/$page/"
          base + "?sort_by=post_date"
        }
        else -> {
          val terms =
            (searchWords + styles.mapNotNull { styleTerms[it] })
              .distinct()
              .joinToString("-") { encodePathSegment(it) }
          if (page <= 1) {
            "$RULEVID_BASE/search/$terms/"
          } else {
            "$RULEVID_BASE/search/$terms/?mode=async" +
              "&function=get_block" +
              "&block_id=list_videos_videos_list_search_result" +
              "&from_videos=$page"
          }
        }
      }
    val html = fetchHtmlRetry(url, "$RULEVID_BASE/")
    val doc = Jsoup.parse(html, RULEVID_BASE)
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (link in doc.select("a[href*=/video/]")) {
      val pageUrl = absoluteUrl(RULEVID_BASE, link.attr("href"))
      val rawId =
        Regex("/video/([0-9]+)/").find(pageUrl)
          ?.groupValues?.getOrNull(1) ?: continue
      val container = ancestorWithCardData(link)
      val title =
        firstNonBlank(
          link.attr("title"),
          container?.selectFirst("img")?.attr("alt"),
          link.selectFirst("img")?.attr("alt"),
          container?.selectFirst(".title, .video-title, h3, h2")?.text(),
          link.text(),
        ) ?: continue
      if (title.length < 2) continue
      val poster =
        firstNonBlank(
          container?.selectFirst("img")?.attr("data-src"),
          container?.selectFirst("img")?.attr("src"),
          link.selectFirst("img")?.attr("data-src"),
          link.selectFirst("img")?.attr("src"),
        )?.let { absoluteUrl(RULEVID_BASE, it) }
      val duration =
        parseDurationText(
          container?.selectFirst(".duration, .time")?.text().orEmpty(),
        )
      val timestamp =
        listOf(link, container)
          .firstNotNullOfOrNull { element ->
            element?.attr("data-timestamp")?.toLongOrNull()
              ?.takeIf { it > 0 }
          }
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.RULEVID,
          rawId = rawId,
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          durationSeconds = duration,
          publishedAtUnix = timestamp,
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 10,
      servedStyles = styles,
    )
  }

  /**
   * 1.0.84: rule34.tube (KVS tube, live 2026-12-07). Latest feed
   * and 3d/2d/mmd category pages are plain listings (84 cards,
   * /latest-updates/<n>/ paging); SFM/Blender have no category
   * (404) and come from search (q=sfm / q=blender), as does any
   * query/ordinary-genre/multi-style combination. Search pages
   * 20 cards; page 2+ is the KVS async block (proven live).
   * Cards carry no tags and no publish date — empty/null, never
   * faked; detail tags prove styles/genres when not served.
   */
  private suspend fun rule34TubePage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val categorySlugs =
      mapOf(
        AnimationStyle.THREE_D to "3d",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.MMD to "mmd",
      )
    val styleTerms =
      mapOf(
        AnimationStyle.THREE_D to "3d",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.SFM to "sfm",
        AnimationStyle.BLENDER to "blender",
        AnimationStyle.GAME_PARODY to "parody",
      )
    val searchWords =
      (listOf(query) + ordinary.toList())
        .flatMap { it.split(Regex("\\s+")) }
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
    val singleStyle = styles.singleOrNull()
    val url: String
    val ajax: Boolean
    val served: Set<AnimationStyle>
    when {
      searchWords.isEmpty() && styles.isEmpty() -> {
        url =
          if (page <= 1) "$RULE34TUBE_BASE/latest-updates/"
          else "$RULE34TUBE_BASE/latest-updates/$page/"
        ajax = false
        served = emptySet()
      }
      searchWords.isEmpty() && singleStyle != null &&
        singleStyle in categorySlugs -> {
        val slug = categorySlugs.getValue(singleStyle!!)
        url =
          if (page <= 1) "$RULE34TUBE_BASE/categories/$slug/"
          else "$RULE34TUBE_BASE/categories/$slug/$page/"
        ajax = false
        served = setOf(singleStyle!!)
      }
      else -> {
        val terms =
          (searchWords + styles.mapNotNull { styleTerms[it] }).distinct()
        val joined = terms.joinToString(" ")
        val path = encodePathSegment(joined)
        if (page <= 1) {
          url = "$RULE34TUBE_BASE/search/$path/"
          ajax = false
        } else {
          url =
            "$RULE34TUBE_BASE/search/$path/?mode=async" +
              "&function=get_block" +
              "&block_id=list_videos_videos_list_search_result" +
              "&q=" + encodeQuery(joined) +
              "&category_ids=&sort_by=post_date" +
              "&from_videos=$page&from_albums=$page"
          ajax = true
        }
        // Style-only search terms are applied by the server
        // (rulevid precedent); game-parody is unproven here, and
        // with a query/ordinary genre every style is proven
        // from detail tags instead.
        served =
          if (searchWords.isEmpty()) styles - AnimationStyle.GAME_PARODY
          else emptySet()
      }
    }
    val html =
      try {
        if (ajax) fetchTextAjax(url, "$RULE34TUBE_BASE/")
        else fetchHtmlRetry(url, "$RULE34TUBE_BASE/")
      } catch (e: HttpStatusException) {
        if (e.code == 404) return SourcePage(emptyList(), 0, false)
        throw e
      }
    val doc = Jsoup.parse(html, RULE34TUBE_BASE)
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (card in doc.select("div.thumb.item")) {
      val link = card.selectFirst("a[href*=/video/]") ?: continue
      val rawUrl = absoluteUrl(RULE34TUBE_BASE, link.attr("href"))
      val pageUrl =
        if (rawUrl.startsWith("http")) rawUrl
        else "$RULE34TUBE_BASE/" + rawUrl.trimStart('/')
      val slug =
        Regex("/video/([^/]+)/").find(pageUrl)
          ?.groupValues?.getOrNull(1) ?: continue
      val title =
        firstNonBlank(
          link.attr("title"),
          card.selectFirst("img")?.attr("alt"),
          link.text(),
        ) ?: continue
      if (title.length < 2) continue
      val poster =
        firstNonBlank(
          card.selectFirst("img")?.attr("src"),
          card.selectFirst("img")?.attr("data-original"),
          card.selectFirst("img")?.attr("data-src"),
        )?.let { absoluteUrl(RULE34TUBE_BASE, it) }
      val duration =
        parseDurationText(card.selectFirst(".time")?.text().orEmpty())
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.RULE34TUBE,
          rawId = slug,
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          durationSeconds = duration,
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 10 && page < 1700,
      servedStyles = served,
    )
  }

  // ------------------------------------------------------------------
  // Animation-tag feeds of the real-film sources (separate mode)
  // ------------------------------------------------------------------

  private suspend fun xVideosPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        AnimationStyle.THREE_D to "3d-animation",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.SFM to "sfm",
        AnimationStyle.BLENDER to "blender",
        AnimationStyle.GAME_PARODY to "game-animation",
      )
    val firstStyle = styles.firstOrNull()
    val slug = firstStyle?.let { slugs[it] } ?: "animation"
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    val result =
      if (searchTerms.isBlank()) {
        client.fetchAnimationTag(SexVideoSource.XVIDEOS, slug, page)
      } else {
        val anchored =
          listOf(searchTerms, firstStyle?.let { slugs[it]?.replace('-', ' ') }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")
        client.searchAnimation(SexVideoSource.XVIDEOS, anchored, page)
      }
    val raw =
      when (result) {
        is NetworkResult.Success -> result.data.map { it.toAnimationItem() }
        is NetworkResult.Error -> return SourcePage(emptyList(), 0, false, failed = true)
      }
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.isNotEmpty() && page < 200,
      servedStyles = if (searchTerms.isBlank() && firstStyle != null) {
        setOf(firstStyle)
      } else {
        emptySet()
      },
    )
  }

  private suspend fun xHamsterPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        AnimationStyle.THREE_D to "3d-animation",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.BLENDER to "blender",
        AnimationStyle.GAME_PARODY to "game-animation",
      )
    val firstStyle = styles.firstOrNull { it in slugs }
    if (styles.isNotEmpty() && firstStyle == null) {
      return SourcePage(emptyList(), 0, false)
    }
    val slug = firstStyle?.let { slugs[it] } ?: "animation"
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    val result =
      if (searchTerms.isBlank()) {
        client.fetchAnimationTag(SexVideoSource.XHAMSTER, slug, page)
      } else {
        val anchored =
          listOf(searchTerms, firstStyle?.let { slugs[it]?.replace('-', ' ') }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")
        client.searchAnimation(SexVideoSource.XHAMSTER, anchored, page)
      }
    val raw =
      when (result) {
        is NetworkResult.Success -> result.data.map { it.toAnimationItem() }
        is NetworkResult.Error -> return SourcePage(emptyList(), 0, false, failed = true)
      }
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.isNotEmpty() && page < 100,
      servedStyles = if (searchTerms.isBlank() && firstStyle != null) {
        setOf(firstStyle)
      } else {
        emptySet()
      },
    )
  }

  /**
   * 1.0.84: Eporner animation-tag feed (separate mode, same
   * isolation as XVideos/xHamster). Only /tag/animation/ and the
   * proven style tags — never the real-film search. Game-parody
   * has no proven Eporner tag: alone it is an honest empty page;
   * beside a query the anchored "<query>-animation" search runs
   * and the style is proven from detail tags.
   */
  private suspend fun epornerPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        AnimationStyle.THREE_D to "3d-animation",
        AnimationStyle.MMD to "mmd",
        AnimationStyle.TWO_D to "2d",
        AnimationStyle.SFM to "sfm",
        AnimationStyle.BLENDER to "blender",
      )
    val firstStyle = styles.firstOrNull { it in slugs }
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    if (styles.isNotEmpty() && firstStyle == null && searchTerms.isBlank()) {
      return SourcePage(emptyList(), 0, false)
    }
    val slug = firstStyle?.let { slugs[it] } ?: "animation"
    val result =
      if (searchTerms.isBlank()) {
        client.fetchAnimationTag(SexVideoSource.EPORNER, slug, page)
      } else {
        client.searchAnimation(SexVideoSource.EPORNER, searchTerms, page)
      }
    val raw =
      when (result) {
        is NetworkResult.Success -> result.data.map { it.toAnimationItem() }
        is NetworkResult.Error -> return SourcePage(emptyList(), 0, false, failed = true)
      }
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.isNotEmpty() && page < 200,
      servedStyles = if (searchTerms.isBlank() && firstStyle != null) {
        setOf(firstStyle)
      } else {
        emptySet()
      },
    )
  }

  private fun SexVideoItem.toAnimationItem(): AnimationItem =
    AnimationItem(
      source =
        when (source) {
          SexVideoSource.XHAMSTER -> StreamingSource.XHAMSTER
          // 1.0.84: Eporner animation keeps the EPORNER identity;
          // the old if/else silently labelled it XVIDEOS.
          SexVideoSource.EPORNER -> StreamingSource.EPORNER
          else -> StreamingSource.XVIDEOS
        },
      rawId = rawId,
      title = cleanTitle(title),
      pageUrl = pageUrl,
      posterUrl = thumbUrl,
      durationSeconds = durationSeconds,
      views = views,
      publishedAtUnix = publishedAtUnix,
      tags = AnimationBlacklist.cleanTags(tags),
    )

  // ------------------------------------------------------------------
  // Genre 3D of the current hentai sources
  // ------------------------------------------------------------------

  private fun genre3dOnly(styles: Set<AnimationStyle>): Boolean =
    styles.all { it == AnimationStyle.THREE_D }

  private suspend fun hentaigasmPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    if (!genre3dOnly(styles)) return SourcePage(emptyList(), 0, false)
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> "$HENTAIGASM_BASE/genre/3d/"
        searchTerms.isBlank() -> "$HENTAIGASM_BASE/genre/3d/page/$page/"
        page <= 1 ->
          "$HENTAIGASM_BASE/genre/3d/?s=" + encodeQuery(searchTerms)
        else ->
          "$HENTAIGASM_BASE/genre/3d/page/$page/?s=" + encodeQuery(searchTerms)
      }
    val html =
      try {
        fetchText(url, "$HENTAIGASM_BASE/")
      } catch (e: HttpStatusException) {
        if (e.code == 404) return SourcePage(emptyList(), 0, false)
        throw e
      }
    val doc = Jsoup.parse(html, HENTAIGASM_BASE)
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (card in doc.select(".item-post")) {
      val link = card.selectFirst("h2.title a[href]") ?: continue
      val pageUrl = absoluteUrl(HENTAIGASM_BASE, link.attr("href"))
      val title = link.text().trim()
      if (pageUrl.isBlank() || title.isBlank()) continue
      val episode =
        Regex("-([0-9]+)-(?:subbed|raw)/?$")
          .find(pageUrl)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
      val poster =
        firstNonBlank(
          card.selectFirst("img")?.attr("data-src"),
          card.selectFirst("img")?.attr("src"),
        )?.let { absoluteUrl(HENTAIGASM_BASE, it) }
      val tags =
        card.classNames()
          .filter { it.startsWith("tag-") }
          .map { it.removePrefix("tag-").replace('-', ' ') }
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.HENTAIGASM,
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = AnimationBlacklist.cleanTags(tags),
          episodeNumber = episode,
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 30 && page < 4,
      servedStyles = setOf(AnimationStyle.THREE_D),
    )
  }

  private suspend fun watchHentaiPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    if (!genre3dOnly(styles)) return SourcePage(emptyList(), 0, false)
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> "$WATCHHENTAI_BASE/genre/3d/"
        searchTerms.isBlank() -> "$WATCHHENTAI_BASE/genre/3d/page/$page/"
        page <= 1 ->
          "$WATCHHENTAI_BASE/genre/3d/?s=" + encodeQuery(searchTerms)
        else ->
          "$WATCHHENTAI_BASE/genre/3d/page/$page/?s=" + encodeQuery(searchTerms)
      }
    val html =
      try {
        fetchText(url, "$WATCHHENTAI_BASE/")
      } catch (e: HttpStatusException) {
        if (e.code == 404) return SourcePage(emptyList(), 0, false)
        throw e
      }
    val doc = Jsoup.parse(html, WATCHHENTAI_BASE)
    val headingLinks =
      doc.select("h2 a[href*=/series/], h3 a[href*=/series/], article a[href*=/series/]")
    val links = if (headingLinks.isNotEmpty()) headingLinks
      else doc.select("a[href*=/series/]")
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (link in links) {
      val pageUrl = absoluteUrl(WATCHHENTAI_BASE, link.attr("href"))
      if (!pageUrl.contains("/series/")) continue
      val container = ancestorWithCardData(link)
      val title =
        firstNonBlank(
          link.attr("title"),
          link.text(),
          container?.selectFirst("h2, h3, .title")?.text(),
          container?.selectFirst("img")?.attr("alt"),
        ) ?: continue
      val poster =
        firstNonBlank(
          container?.selectFirst("img")?.attr("data-src"),
          container?.selectFirst("img")?.attr("src"),
          link.selectFirst("img")?.attr("src"),
        )?.let { absoluteUrl(WATCHHENTAI_BASE, it) }
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.WATCHHENTAI,
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = listOf("3d"),
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 30 && page < 2,
      servedStyles = setOf(AnimationStyle.THREE_D),
    )
  }

  private suspend fun hentaiMamaPage(
    query: String,
    styles: Set<AnimationStyle>,
    ordinary: Set<String>,
    page: Int,
  ): SourcePage {
    if (!genre3dOnly(styles)) return SourcePage(emptyList(), 0, false)
    val searchTerms = listOf(query, ordinary.joinToString(" "))
      .filter { it.isNotBlank() }.joinToString(" ").trim()
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> "$HENTAIMAMA_BASE/genre/3d/"
        searchTerms.isBlank() -> "$HENTAIMAMA_BASE/genre/3d/page/$page/"
        page <= 1 ->
          "$HENTAIMAMA_BASE/genre/3d/?s=" + encodeQuery(searchTerms)
        else ->
          "$HENTAIMAMA_BASE/genre/3d/page/$page/?s=" + encodeQuery(searchTerms)
      }
    val html =
      try {
        fetchText(url, "$HENTAIMAMA_BASE/")
      } catch (e: HttpStatusException) {
        if (e.code == 404) return SourcePage(emptyList(), 0, false)
        throw e
      }
    val doc = Jsoup.parse(html, HENTAIMAMA_BASE)
    val headingLinks =
      doc.select("h2 a[href*=/tvshows/], h3 a[href*=/tvshows/], article a[href*=/tvshows/]")
    val links = if (headingLinks.isNotEmpty()) headingLinks
      else doc.select("a[href*=/tvshows/]")
    val byUrl = LinkedHashMap<String, AnimationItem>()
    for (link in links) {
      val pageUrl = absoluteUrl(HENTAIMAMA_BASE, link.attr("href"))
      if (!pageUrl.contains("/tvshows/")) continue
      val container = ancestorWithCardData(link)
      val title =
        firstNonBlank(
          link.attr("title"),
          link.text(),
          container?.selectFirst("h2, h3, .title")?.text(),
          container?.selectFirst("img")?.attr("alt"),
        ) ?: continue
      val poster =
        firstNonBlank(
          container?.selectFirst("img")?.attr("data-src"),
          container?.selectFirst("img")?.attr("src"),
          link.selectFirst("img")?.attr("src"),
        )?.let { absoluteUrl(HENTAIMAMA_BASE, it) }
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.HENTAIMAMA,
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = listOf("3d"),
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 20 && page < 6,
      servedStyles = setOf(AnimationStyle.THREE_D),
    )
  }

  // ------------------------------------------------------------------
  // Details + playback. Detail tags are checked here every time;
  // a blacklisted item answers NotFound, never a playable link.
  // ------------------------------------------------------------------

  suspend fun fetchDetails(item: AnimationItem): NetworkResult<AnimationDetails> {
    return try {
      if (AnimationBlacklist.isBlockedText(item.title)) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val details =
        when (item.source) {
          StreamingSource.RULE34VIDEO -> kvsDetails(item, RULE34VIDEO_BASE)
          StreamingSource.RULEVID -> kvsDetails(item, RULEVID_BASE)
          StreamingSource.RULE34TUBE -> rule34TubeDetails(item)
          StreamingSource.PORN3DX -> porn3dxDetails(item)
          StreamingSource.XVIDEOS, StreamingSource.XHAMSTER,
          StreamingSource.EPORNER -> {
            val client = sexVideo
              ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
            val sexItem = item.toSexVideoItem()
            when (val tags = client.fetchAnimationTags(sexItem)) {
              is NetworkResult.Success -> {
                // 1.0.84: RAW detail tags checked BEFORE
                // cleanTags strips blocked ones (the post-clean
                // check below could never fire). This also makes
                // the check real for XVideos/xHamster.
                val rawTags = tags.data + item.tags
                if (AnimationBlacklist.isBlockedTags(rawTags)) {
                  return NetworkResult.Error(NetworkFailure.NotFound())
                }
                AnimationDetails(
                  item.copy(tags = AnimationBlacklist.cleanTags(rawTags)),
                )
              }
              is NetworkResult.Error -> return NetworkResult.Error(tags.failure)
            }
          }
          StreamingSource.HENTAIGASM -> hentaigasmDetails(item)
          StreamingSource.WATCHHENTAI -> watchHentaiDetails(item)
          StreamingSource.HENTAIMAMA -> hentaiMamaDetails(item)
          else -> return NetworkResult.Error(NetworkFailure.NotFound())
        }
      if (AnimationBlacklist.isBlockedText(details.item.title) ||
        AnimationBlacklist.isBlockedTags(details.item.tags)
      ) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        NetworkResult.Success(details)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  suspend fun resolveStreams(
    item: AnimationItem,
    episodeNumber: Int,
    episodePageUrl: String?,
  ): NetworkResult<List<StreamLink>> {
    return try {
      if (AnimationBlacklist.isBlockedText(item.title)) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val links =
        when (item.source) {
          StreamingSource.RULE34VIDEO -> kvsLinks(item, RULE34VIDEO_BASE)
          StreamingSource.RULEVID -> kvsLinks(item, RULEVID_BASE)
          StreamingSource.RULE34TUBE -> rule34TubeLinks(item)
          StreamingSource.PORN3DX -> porn3dxLinks(item)
          StreamingSource.XVIDEOS, StreamingSource.XHAMSTER,
          StreamingSource.EPORNER -> {
            val details = fetchDetails(item)
            if (details is NetworkResult.Error) {
              return NetworkResult.Error(details.failure)
            }
            val client = sexVideo
              ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
            // 1.0.84: Eporner animation resolves via the proven
            // xhr player path, never the real-film gvideo path.
            val linkResult =
              if (item.source == StreamingSource.EPORNER) {
                client.fetchAnimationVideoLinks(item.toSexVideoItem())
              } else {
                client.fetchVideoLinks(item.toSexVideoItem())
              }
            when (val result = linkResult) {
              is NetworkResult.Success ->
                result.data
                  .filter { (it.height ?: 0) <= MAX_ADULT_HEIGHT }
                  .map { link ->
                    StreamLink(
                      url = link.url,
                      qualityLabel = link.qualityLabel,
                      isDirectHlsOrVideo = true,
                      audioType = StreamAudioType.PERSIAN_SUB,
                      source = item.source,
                      headers = adultHeaders(item.pageUrl),
                      matchedTitle = item.title,
                      downloadUrl = if (link.isDirectMp4) link.url else null,
                    )
                  }
              is NetworkResult.Error -> return NetworkResult.Error(result.failure)
            }
          }
          StreamingSource.HENTAIGASM -> {
            val details = fetchDetails(item)
            if (details is NetworkResult.Error) {
              return NetworkResult.Error(details.failure)
            }
            val client = hentaigasm
              ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
            when (val result = client.fetchEpisodeLinks(item.pageUrl)) {
              is NetworkResult.Success ->
                listOf(
                  StreamLink(
                    url = result.data.url,
                    qualityLabel = "",
                    isDirectHlsOrVideo = true,
                    audioType = StreamAudioType.PERSIAN_SUB,
                    source = item.source,
                    headers = adultHeaders("$HENTAIGASM_BASE/"),
                    matchedTitle = item.title,
                    downloadUrl = result.data.url,
                  ),
                )
              is NetworkResult.Error -> return NetworkResult.Error(result.failure)
            }
          }
          StreamingSource.WATCHHENTAI -> {
            val details =
              when (val result = fetchDetails(item)) {
                is NetworkResult.Success -> result.data
                is NetworkResult.Error -> return NetworkResult.Error(result.failure)
              }
            val episodeUrl =
              episodePageUrl
                ?: details.episodePageUrls.getOrNull(episodeNumber - 1)
                ?: details.episodePageUrls.firstOrNull()
                ?: item.pageUrl
            val client = watchHentai
              ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
            when (val result = client.fetchEpisodeMp4(episodeUrl)) {
              is NetworkResult.Success ->
                listOf(
                  StreamLink(
                    url = result.data,
                    qualityLabel = "Auto",
                    isDirectHlsOrVideo = true,
                    audioType = StreamAudioType.PERSIAN_SUB,
                    source = item.source,
                    headers = adultHeaders("$WATCHHENTAI_BASE/"),
                    matchedTitle = item.title,
                    downloadUrl = result.data,
                  ),
                )
              is NetworkResult.Error -> return NetworkResult.Error(result.failure)
            }
          }
          StreamingSource.HENTAIMAMA -> {
            val details =
              when (val result = fetchDetails(item)) {
                is NetworkResult.Success -> result.data
                is NetworkResult.Error -> return NetworkResult.Error(result.failure)
              }
            val episodeUrl =
              episodePageUrl
                ?: details.episodePageUrls.getOrNull(episodeNumber - 1)
                ?: details.episodePageUrls.firstOrNull()
                ?: item.pageUrl
            val client = hentaiMama
              ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
            when (val result = client.fetchEpisodeLinks(episodeUrl)) {
              is NetworkResult.Success ->
                result.data.map { link ->
                  StreamLink(
                    url = link.url,
                    qualityLabel = link.qualityLabel,
                    isDirectHlsOrVideo = true,
                    audioType = StreamAudioType.PERSIAN_SUB,
                    source = item.source,
                    headers = adultHeaders(episodeUrl),
                    matchedTitle = item.title,
                    downloadUrl =
                      if (link.url.contains(".m3u8")) null else link.url,
                  )
                }
              is NetworkResult.Error -> return NetworkResult.Error(result.failure)
            }
          }
          else -> return NetworkResult.Error(NetworkFailure.NotFound())
        }
      val capped =
        links
          .filter { link ->
            val height = qualityHeight(link.qualityLabel)
            height == null || height <= MAX_ADULT_HEIGHT
          }
          .distinctBy { it.url }
          .sortedByDescending { qualityHeight(it.qualityLabel) ?: 0 }
      if (capped.isEmpty()) {
        NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } else {
        capped.forEach { AdultProxyHosts.rememberStreamHost(it.url) }
        NetworkResult.Success(capped)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  private fun AnimationItem.toSexVideoItem(): SexVideoItem =
    SexVideoItem(
      source =
        when (source) {
          StreamingSource.XHAMSTER -> SexVideoSource.XHAMSTER
          // 1.0.84: see toAnimationItem — Eporner must not fall
          // through to XVIDEOS.
          StreamingSource.EPORNER -> SexVideoSource.EPORNER
          else -> SexVideoSource.XVIDEOS
        },
      rawId = rawId,
      title = title,
      pageUrl = pageUrl,
      thumbUrl = posterUrl,
      durationSeconds = durationSeconds,
      views = views,
      ratingPercent = null,
      publishedAtUnix = publishedAtUnix,
      tags = tags,
    )

  private suspend fun kvsDetails(
    item: AnimationItem,
    base: String,
  ): AnimationDetails {
    val html = fetchHtmlRetry(item.pageUrl, "$base/")
    return AnimationDetails(parseKvsDetails(item, html, base))
  }

  private fun parseKvsDetails(
    item: AnimationItem,
    html: String,
    base: String,
  ): AnimationItem {
    val doc = Jsoup.parse(html, base)
    val tags = LinkedHashSet<String>()
    for (field in listOf("video_categories", "video_tags")) {
      flashvarsValue(html, field)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotBlank() }
        ?.let { tags.addAll(it) }
    }
    for (link in doc.select("a[href*=/categories/], a[href*=/tags/]")) {
      val text = link.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    // 1.0.84: RAW detail tags checked BEFORE cleanTags strips
    // blocked ones; the old post-clean check could never fire.
    // Applies to rule34video/rulevid too — the intended
    // blacklist behavior, now real. Blocked answers NotFound
    // via mapFailure.
    if (AnimationBlacklist.isBlockedTags(tags.toList())) {
      throw AnimationBlockedException()
    }
    val description =
      firstNonBlank(
        doc.selectFirst("meta[name=description]")?.attr("content"),
        doc.selectFirst("meta[property=og:description]")?.attr("content"),
        jsonLdString(html, "description"),
      )
    val poster =
      firstNonBlank(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        item.posterUrl,
      )?.let { absoluteUrl(base, it) }
    val duration =
      parseIsoDuration(jsonLdString(html, "duration"))
        ?: flashvarsValue(html, "video_duration")?.toIntOrNull()
        ?: item.durationSeconds
    return item.copy(
      posterUrl = poster?.takeIf { it.startsWith("http") } ?: item.posterUrl,
      durationSeconds = duration,
      tags = AnimationBlacklist.cleanTags(tags.toList()),
      description = description?.takeIf { it.isNotBlank() } ?: item.description,
    )
  }

  private suspend fun kvsLinks(
    item: AnimationItem,
    base: String,
  ): List<StreamLink> {
    val html = fetchHtmlRetry(item.pageUrl, "$base/")
    val details = parseKvsDetails(item, html, base)
    if (AnimationBlacklist.isBlockedTags(details.tags)) {
      throw AnimationBlockedException()
    }
    val fields =
      listOf(
        "video_url" to "video_url_text",
        "video_alt_url" to "video_alt_url_text",
        "video_alt_url2" to "video_alt_url2_text",
        "video_alt_url3" to "video_alt_url3_text",
      )
    val links = ArrayList<StreamLink>()
    for ((urlField, textField) in fields) {
      val url = flashvarsValue(html, urlField)?.trim().orEmpty()
      if (!url.startsWith("http")) continue
      val labelText = flashvarsValue(html, textField).orEmpty()
      val height = qualityHeight(labelText)
      if (height != null && height > MAX_ADULT_HEIGHT) continue
      links.add(
        StreamLink(
          url = url,
          qualityLabel =
            if (height != null) "${height}p"
            else normalizeQualityLabel(labelText),
          isDirectHlsOrVideo = true,
          audioType = StreamAudioType.PERSIAN_SUB,
          source = item.source,
          headers = adultHeaders(item.pageUrl),
          matchedTitle = item.title,
          downloadUrl = url,
        ),
      )
    }
    return links
  }

  private suspend fun rule34TubeDetails(
    item: AnimationItem,
  ): AnimationDetails {
    val html = fetchHtmlRetry(item.pageUrl, "$RULE34TUBE_BASE/")
    return AnimationDetails(parseKvsDetails(item, html, RULE34TUBE_BASE))
  }

  /**
   * 1.0.84: rule34.tube playback (proven live through the proxy
   * 2026-12-07). The video page is fetched FRESH from the same
   * proxy exit on every play (cache-buster): the get_file token
   * is IP-bound and a cached page answers 410. The raw
   * flashvars URL is function/0/-prefixed with a scrambled hash
   * (raw = 404); after [decodeKvsGetFileUrl] it 302s to
   * cdn.rule34.tube and Ranges 206. Only 720p was seen live;
   * alt fields are read anyway and the 720p cap still applies.
   */
  private suspend fun rule34TubeLinks(item: AnimationItem): List<StreamLink> {
    val separator = if ("?" in item.pageUrl) "&" else "?"
    val freshUrl =
      item.pageUrl + separator + "cb=" + System.currentTimeMillis()
    val html = fetchHtmlRetry(freshUrl, "$RULE34TUBE_BASE/")
    // Raw detail-tag blacklist check (throws when blocked).
    parseKvsDetails(item, html, RULE34TUBE_BASE)
    val licenseCode = flashvarsValue(html, "license_code").orEmpty()
    val fields =
      listOf(
        "video_url" to "video_url_text",
        "video_alt_url" to "video_alt_url_text",
        "video_alt_url2" to "video_alt_url2_text",
        "video_alt_url3" to "video_alt_url3_text",
      )
    val links = ArrayList<StreamLink>()
    for ((urlField, textField) in fields) {
      val rawUrl = flashvarsValue(html, urlField)?.trim().orEmpty()
      val stripped = rawUrl.replace(Regex("^function/[0-9]+/"), "")
      if (!stripped.startsWith("http")) continue
      val url = decodeKvsGetFileUrl(stripped, licenseCode)
      val labelText = flashvarsValue(html, textField).orEmpty()
      val height = qualityHeight(labelText) ?: qualityHeight(url)
      if (height != null && height > MAX_ADULT_HEIGHT) continue
      links.add(
        StreamLink(
          url = url,
          qualityLabel =
            if (height != null) "${height}p"
            else normalizeQualityLabel(labelText),
          isDirectHlsOrVideo = true,
          audioType = StreamAudioType.PERSIAN_SUB,
          source = item.source,
          headers = adultHeaders(item.pageUrl),
          matchedTitle = item.title,
          downloadUrl = url,
        ),
      )
    }
    return links
  }

  /**
   * KVS kt_player scrambles the first 32 chars of the get_file
   * hash with the page license_code (standard algorithm, proven
   * live on rule34.tube 2026-12-07). Anything unexpected returns
   * the URL unchanged rather than a guessed decode.
   */
  private fun decodeKvsGetFileUrl(url: String, licenseCode: String): String {
    val match =
      Regex("(get_file/[0-9]+/)([0-9a-fA-F]{40})(/)").find(url)
        ?: return url
    val digits = licenseCode.filter { it.isDigit() }
    if (digits.length < 8) return url
    val licenseValues = digits.map { it.digitToInt() }
    val modLicense = digits.replace('0', '1')
    val center = modLicense.length / 2
    val left = modLicense.substring(0, center + 1).toLongOrNull()
      ?: return url
    val right = modLicense.substring(center).toLongOrNull()
      ?: return url
    val mod = (4L * kotlin.math.abs(left - right)).toString()
    if (mod.length < center + 1) return url
    val modDigits = mod.substring(0, center + 1).map { it.digitToInt() }
    val token = ArrayList<Int>(32)
    for (i in modDigits.indices) {
      for (offset in 0..3) {
        val base = licenseValues.getOrNull(i + offset) ?: return url
        token.add((base + modDigits[i]) % 10)
      }
    }
    if (token.size != 32) return url
    val hash = match.groupValues[2]
    val index = (0 until 32).toMutableList()
    var acc = 0
    for (src in 31 downTo 0) {
      acc += token[src]
      val dest = (src + acc) % 32
      val tmp = index[src]
      index[src] = index[dest]
      index[dest] = tmp
    }
    val decoded =
      index.map { hash[it] }.joinToString("") + hash.substring(32)
    return url.substring(0, match.range.first) +
      match.groupValues[1] + decoded + match.groupValues[3] +
      url.substring(match.range.last + 1)
  }

  private suspend fun porn3dxDetails(item: AnimationItem): AnimationDetails {
    val html = fetchHtmlRetry(item.pageUrl, "$PORN3DX_BASE/")
    return AnimationDetails(parsePorn3dxDetails(item, html))
  }

  private fun parsePorn3dxDetails(
    item: AnimationItem,
    html: String,
  ): AnimationItem {
    val doc = Jsoup.parse(html, PORN3DX_BASE)
    val tags = LinkedHashSet<String>()
    for (link in doc.select("a[href*=/tag/]")) {
      val href = link.absUrl("href").ifBlank { link.attr("href") }
      val slug =
        href.substringAfter("/tag/", "")
          .substringBefore("/")
          .substringBefore("?")
          .trim()
      if (slug.isNotBlank()) tags.add(slug.replace('-', ' '))
      val text = link.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    if (tags.isEmpty()) {
      for (match in Regex("/tag/([a-z0-9][a-z0-9-]*)").findAll(html)) {
        match.groupValues.getOrNull(1)?.let {
          tags.add(it.replace('-', ' '))
        }
      }
    }
    val description =
      firstNonBlank(
        doc.selectFirst("meta[name=description]")?.attr("content"),
        doc.selectFirst("meta[property=og:description]")?.attr("content"),
      )
    val poster =
      firstNonBlank(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        item.posterUrl,
      )
    val duration =
      Regex("\"duration\"\\s*:\\s*([0-9]+)")
        .find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?: item.durationSeconds
    return item.copy(
      posterUrl = poster?.takeIf { it.startsWith("http") } ?: item.posterUrl,
      durationSeconds = duration,
      tags = AnimationBlacklist.cleanTags(tags.toList()),
      description = description?.takeIf { it.isNotBlank() } ?: item.description,
    )
  }

  private suspend fun porn3dxLinks(item: AnimationItem): List<StreamLink> {
    val html = fetchHtmlRetry(item.pageUrl, "$PORN3DX_BASE/")
    val details = parsePorn3dxDetails(item, html)
    if (AnimationBlacklist.isBlockedTags(details.tags)) {
      throw AnimationBlockedException()
    }
    val masterUrl =
      Regex("https://m\\.porn3dx\\.com/media/[^\"' ]+/hls-v5/master\\.m3u8")
        .find(html)?.value
        ?: return emptyList()
    val master = fetchText(masterUrl, item.pageUrl)
    var audioLine: String? = null
    val variants = ArrayList<Pair<Int, Pair<String, String>>>()
    val lines = master.lines().map { it.trim() }
    var index = 0
    while (index < lines.size) {
      val line = lines[index]
      if (line.startsWith("#EXT-X-MEDIA:") &&
        line.contains("TYPE=AUDIO")
      ) {
        audioLine = absolutizePlaylistLine(masterUrl, line)
      }
      if (line.startsWith("#EXT-X-STREAM-INF:")) {
        val resolution =
          Regex("RESOLUTION=([0-9]+)x([0-9]+)").find(line)
        val width = resolution?.groupValues?.getOrNull(1)?.toIntOrNull()
        val height = resolution?.groupValues?.getOrNull(2)?.toIntOrNull()
        val quality =
          if (width != null && height != null) minOf(width, height)
          else qualityHeight(line)
        val variantPath =
          lines.drop(index + 1).firstOrNull {
            it.isNotBlank() && !it.startsWith("#")
          }
        if (quality != null && quality <= MAX_ADULT_HEIGHT &&
          variantPath != null
        ) {
          val variantUrl =
            URI(masterUrl).resolve(variantPath).toString()
          variants.add(quality to (line to variantUrl))
        }
      }
      index++
    }
    if (variants.isEmpty()) return emptyList()
    return variants
      .sortedByDescending { it.first }
      .distinctBy { it.first }
      .map { (quality, streamInfAndUrl) ->
        val (streamInf, variantUrl) = streamInfAndUrl
        val url =
          if (audioLine == null) {
            variantUrl
          } else {
            // The master also carries >720p renditions and a
            // separate audio track. A one-variant synthetic
            // playlist keeps the proven audio while making the
            // 720p cap structural instead of adaptive luck.
            val playlist =
              buildString {
                appendLine("#EXTM3U")
                appendLine("#EXT-X-VERSION:7")
                appendLine(audioLine)
                appendLine(streamInf)
                appendLine(variantUrl)
              }
            "data:application/vnd.apple.mpegurl;base64," +
              Base64.encodeToString(
                playlist.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP,
              )
          }
        StreamLink(
          url = url,
          qualityLabel = "${quality}p",
          isDirectHlsOrVideo = true,
          audioType = StreamAudioType.PERSIAN_SUB,
          source = item.source,
          headers = adultHeaders(item.pageUrl),
          matchedTitle = item.title,
          downloadUrl = null,
        )
      }
  }

  private fun absolutizePlaylistLine(masterUrl: String, line: String): String {
    val uriMatch = Regex("URI=\"([^\"]+)\"").find(line)
      ?: return line
    val raw = uriMatch.groupValues.getOrNull(1) ?: return line
    val absolute = URI(masterUrl).resolve(raw).toString()
    return line.replace("URI=\"$raw\"", "URI=\"$absolute\"")
  }

  private suspend fun hentaigasmDetails(
    item: AnimationItem,
  ): AnimationDetails {
    val html = fetchText(item.pageUrl, "$HENTAIGASM_BASE/")
    val doc = Jsoup.parse(html, HENTAIGASM_BASE)
    val tags = LinkedHashSet<String>()
    tags.addAll(item.tags)
    for (link in doc.select("a[href*=/genre/], a[href*=/tag/]")) {
      val text = link.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    val description =
      firstNonBlank(
        doc.selectFirst("meta[name=description]")?.attr("content"),
        doc.selectFirst("meta[property=og:description]")?.attr("content"),
      )
    val poster =
      firstNonBlank(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        item.posterUrl,
      )?.let { absoluteUrl(HENTAIGASM_BASE, it) }
    return AnimationDetails(
      item.copy(
        posterUrl = poster?.takeIf { it.startsWith("http") } ?: item.posterUrl,
        tags = AnimationBlacklist.cleanTags(tags.toList()),
        description = description?.takeIf { it.isNotBlank() } ?: item.description,
      ),
      episodePageUrls = listOf(item.pageUrl),
      episodeTitles = listOf(item.title),
    )
  }

  private suspend fun watchHentaiDetails(
    item: AnimationItem,
  ): AnimationDetails {
    val html = fetchText(item.pageUrl, "$WATCHHENTAI_BASE/")
    val doc = Jsoup.parse(html, WATCHHENTAI_BASE)
    val tags = LinkedHashSet<String>()
    tags.addAll(item.tags)
    for (link in doc.select(".sgeneros a, a[href*=/genre/]")) {
      val text = link.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    val description =
      firstNonBlank(
        doc.selectFirst("meta[name=description]")?.attr("content"),
        doc.selectFirst("meta[property=og:description]")?.attr("content"),
        doc.selectFirst(".wp-content p, .description p")?.text(),
      )
    val poster =
      firstNonBlank(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        item.posterUrl,
      )?.let { absoluteUrl(WATCHHENTAI_BASE, it) }
    val episodes =
      if (item.pageUrl.contains("/series/")) {
        when (val result = watchHentai?.fetchSeriesEpisodes(item.pageUrl)) {
          is NetworkResult.Success -> result.data
          else -> emptyList()
        }
      } else {
        emptyList()
      }
    return AnimationDetails(
      item.copy(
        posterUrl = poster?.takeIf { it.startsWith("http") } ?: item.posterUrl,
        tags = AnimationBlacklist.cleanTags(tags.toList()),
        description = description?.takeIf { it.isNotBlank() } ?: item.description,
      ),
      episodePageUrls =
        episodes.map { it.url }.ifEmpty { listOf(item.pageUrl) },
      episodeTitles =
        episodes.map { it.title }.ifEmpty { listOf(item.title) },
    )
  }

  private suspend fun hentaiMamaDetails(
    item: AnimationItem,
  ): AnimationDetails {
    val html = fetchText(item.pageUrl, "$HENTAIMAMA_BASE/")
    val doc = Jsoup.parse(html, HENTAIMAMA_BASE)
    val tags = LinkedHashSet<String>()
    tags.addAll(item.tags)
    for (link in doc.select("a[href*=/genre/]")) {
      val text = link.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    val description =
      firstNonBlank(
        doc.selectFirst("meta[name=description]")?.attr("content"),
        doc.selectFirst("meta[property=og:description]")?.attr("content"),
      )
    val poster =
      firstNonBlank(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        item.posterUrl,
      )?.let { absoluteUrl(HENTAIMAMA_BASE, it) }
    val episodes =
      if (item.pageUrl.contains("/tvshows/")) {
        when (val result = hentaiMama?.fetchSeriesEpisodes(item.pageUrl)) {
          is NetworkResult.Success -> result.data
          else -> emptyList()
        }
      } else {
        emptyList()
      }
    return AnimationDetails(
      item.copy(
        posterUrl = poster?.takeIf { it.startsWith("http") } ?: item.posterUrl,
        tags = AnimationBlacklist.cleanTags(tags.toList()),
        description = description?.takeIf { it.isNotBlank() } ?: item.description,
      ),
      episodePageUrls =
        episodes.map { it.url }.ifEmpty { listOf(item.pageUrl) },
      episodeTitles =
        episodes.map { it.title }.ifEmpty { listOf(item.title) },
    )
  }

  private class AnimationBlockedException : Exception()

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  private fun adultHeaders(referer: String): Map<String, String> =
    mapOf(
      "Referer" to referer,
      "User-Agent" to CHROME_USER_AGENT,
    )

  private suspend fun fetchText(url: String, referer: String?): String {
    val builder =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
    if (!referer.isNullOrBlank()) builder.header("Referer", referer)
    return okHttpClient.fetchTextCancellable(builder.build())
  }

  /** KVS async-block fetch (search paging) with the XHR header. */
  private suspend fun fetchTextAjax(url: String, referer: String?): String {
    val builder =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .header("X-Requested-With", "XMLHttpRequest")
    if (!referer.isNullOrBlank()) builder.header("Referer", referer)
    return okHttpClient.fetchTextCancellable(builder.build())
  }

  /**
   * KVS pages occasionally arrive truncated through the proxy.
   * One retry when the body is implausibly short; a real 404
   * still surfaces from the first attempt.
   */
  private suspend fun fetchHtmlRetry(url: String, referer: String?): String {
    val first = fetchText(url, referer)
    if (first.length >= MIN_HTML_BYTES) return first
    val second = fetchText(url, referer)
    return if (second.length > first.length) second else first
  }

  private fun filterByQuery(
    items: List<AnimationItem>,
    query: String,
  ): List<AnimationItem> {
    val tokens = queryTokens(query)
    val clean =
      items.filter {
        !AnimationBlacklist.isBlockedText(it.title) &&
          !AnimationBlacklist.isBlockedTags(it.tags)
      }
    if (tokens.isEmpty()) return clean
    return clean.filter { item ->
      val titleTokens =
        AnimationBlacklist.normalize(item.title).split(' ').toSet()
      val tagTokens =
        item.tags.flatMap {
          AnimationBlacklist.normalize(it).split(' ')
        }.toSet()
      tokens.all { it in titleTokens || it in tagTokens }
    }
  }

  private fun queryTokens(query: String): List<String> =
    AnimationBlacklist.normalize(query)
      .split(' ')
      .filter { it.length >= 2 || it.any { ch -> ch.isDigit() } }
      .distinct()

  private fun ancestorWithCardData(element: Element): Element? {
    var current: Element? = element
    var depth = 0
    while (current != null && depth < 5) {
      if (current.selectFirst("img") != null ||
        current.hasAttr("data-timestamp")
      ) {
        return current
      }
      current = current.parent()
      depth++
    }
    return element.parent()
  }

  private fun firstNonBlank(vararg values: String?): String? =
    values.firstOrNull { !it.isNullOrBlank() }?.trim()

  private fun cleanTitle(raw: String): String =
    Jsoup.parse(raw).text().trim().ifBlank { raw.trim() }

  private fun absoluteUrl(base: String, raw: String): String {
    val trimmed = raw.trim()
    return when {
      trimmed.startsWith("http://") || trimmed.startsWith("https://") ->
        trimmed.substringBefore("#")
      trimmed.startsWith("//") -> "https:$trimmed".substringBefore("#")
      trimmed.startsWith("/") -> (base.trimEnd('/') + trimmed).substringBefore("#")
      else -> trimmed.substringBefore("#")
    }
  }

  private fun encodeQuery(value: String): String =
    URLEncoder.encode(value.trim(), "UTF-8")

  private fun encodePathSegment(value: String): String =
    URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

  private fun parseDurationText(raw: String): Int? {
    val text = raw.trim().lowercase()
    if (text.isBlank()) return null
    Regex("([0-9]+)\\s*min").find(text)?.let { match ->
      return match.groupValues[1].toIntOrNull()?.times(60)?.takeIf { it > 0 }
    }
    val parts =
      text.split(':').mapNotNull { it.trim().toIntOrNull() }
    if (parts.size !in 2..3) return null
    var total = 0
    for (part in parts) total = total * 60 + part
    return total.takeIf { it > 0 }
  }

  private fun parseRelativeUnix(text: String): Long? {
    val match =
      Regex(
        "([0-9]+)\\s*(second|minute|hour|day|week|month|year)s?\\s+ago",
        RegexOption.IGNORE_CASE,
      ).find(text) ?: return null
    val amount = match.groupValues[1].toLongOrNull() ?: return null
    val unitSeconds =
      when (match.groupValues[2].lowercase()) {
        "second" -> 1L
        "minute" -> 60L
        "hour" -> 3_600L
        "day" -> 86_400L
        "week" -> 604_800L
        "month" -> 2_592_000L
        "year" -> 31_536_000L
        else -> return null
      }
    return System.currentTimeMillis() / 1000L - amount * unitSeconds
  }

  private fun parsePublishedAt(value: Any?): Long? {
    return when (value) {
      is Number -> {
        val raw = value.toLong()
        when {
          raw > 10_000_000_000L -> raw / 1000L
          raw > 0L -> raw
          else -> null
        }
      }
      is String -> {
        val trimmed = value.trim()
        trimmed.toLongOrNull()?.let { return parsePublishedAt(it) }
        val patterns =
          listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd HH:mm:ss",
          )
        for (pattern in patterns) {
          try {
            val format = SimpleDateFormat(pattern, Locale.US)
            if (pattern.endsWith("'Z'")) {
              format.timeZone = TimeZone.getTimeZone("UTC")
            }
            format.parse(trimmed)?.time?.div(1000L)?.let { return it }
          } catch (_: Exception) {
            // Try the next known shape.
          }
        }
        null
      }
      else -> null
    }
  }

  private fun flashvarsValue(html: String, field: String): String? {
    val single =
      Regex(field + "\\s*:\\s*'([^']*)'")
        .find(html)?.groupValues?.getOrNull(1)
    if (!single.isNullOrBlank()) return single.replace("\\/","/")
    val double =
      Regex(field + "\\s*:\\s*\"([^\"]*)\"")
        .find(html)?.groupValues?.getOrNull(1)
    return double?.replace("\\/","/")?.takeIf { it.isNotBlank() }
  }

  private fun jsonLdString(html: String, field: String): String? =
    Regex(
      "\"" + field + "\"\\s*:\\s*\"([^\"]+)\"",
    ).find(html)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }

  private fun parseIsoDuration(raw: String?): Int? {
    if (raw.isNullOrBlank()) return null
    val match =
      Regex("PT(?:([0-9]+)H)?(?:([0-9]+)M)?(?:([0-9]+)S)?")
        .find(raw.trim()) ?: return null
    val hours = match.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
    val minutes = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
    val seconds = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
    return (hours * 3600 + minutes * 60 + seconds).takeIf { it > 0 }
  }

  private fun qualityHeight(label: String): Int? =
    Regex("([0-9]{3,4})\\s*p", RegexOption.IGNORE_CASE)
      .find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()

  private fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is AnimationBlockedException -> NetworkFailure.NotFound(e)
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }

  private companion object {
    const val RULE34VIDEO_BASE = "https://rule34video.com"
    const val PORN3DX_BASE = "https://porn3dx.com"
    const val RULEVID_BASE = "https://rulevid.com"
    const val RULE34TUBE_BASE = "https://rule34.tube"
    const val HENTAIGASM_BASE = "https://hentaigasm.com"
    const val WATCHHENTAI_BASE = "https://watchhentai.net"
    const val HENTAIMAMA_BASE = "https://hentaimama.io"
    const val SOURCE_TIMEOUT_MS = 20_000L
    const val MAX_MERGED_PAGE_ITEMS = 80
    const val MAX_VERIFY_CANDIDATES = 60
    const val VERIFY_CHUNK_SIZE = 8
    const val MIN_HTML_BYTES = 2_000
    const val MAX_ADULT_HEIGHT = 720
  }
}
