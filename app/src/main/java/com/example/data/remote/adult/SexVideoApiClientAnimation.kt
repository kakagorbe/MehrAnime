package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Animation-mode entry points for [SexVideoApiClient] (fix199),
 * split out like SexVideoApiClientChannels.kt /
 * SexVideoApiClientSources.kt so each file stays under the
 * single-file push size cap. Moved verbatim from
 * SexVideoApiClient.kt as extension functions; the five helpers
 * they call there (pornhubSearch, redTubeSearch, epornerTagUrl,
 * epornerAnimationSlug, epornerAnimationVideoLinks) became internal for this split.
 * Behaviour is unchanged.
 */

/**
 * 1.0.83: animation-tag feed for XVideos/xHamster (1.0.84:
 * plus Eporner, animation/style TAG pages only). This is a
 * separate mode from real sex-video search/feeds: callers pass an
 * animation/style tag slug and receive the same card shape, but
 * the items are registered as animation by the caller and never
 * enter the sex-video registry or home rows.
 */
suspend fun SexVideoApiClient.fetchAnimationTag(
  source: SexVideoSource,
  tagSlug: String,
  page: Int,
): NetworkResult<List<SexVideoItem>> {
  return try {
    val slug = tagSlug.trim().trim('/').lowercase()
    if (slug.isBlank()) return NetworkResult.Error(NetworkFailure.NotFound())
    val safePage = page.coerceAtLeast(1)
    val items =
      when (source) {
        SexVideoSource.XVIDEOS -> {
          val suffix = if (safePage <= 1) "" else "/${safePage - 1}"
          parseXVideosCards(
            fetchText("https://www.xvideos.com/tags/s:uploaddate/$slug$suffix"),
            SexVideoSource.XVIDEOS,
          )
        }
        SexVideoSource.XHAMSTER -> {
          if (safePage > 100) emptyList()
          else {
            val suffix = if (safePage <= 1) "" else "/$safePage"
            parseXHamsterObjects(
              fetchText("https://xhamster.com/tags/$slug/newest$suffix"),
            )
          }
        }
        SexVideoSource.EPORNER -> {
          // 1.0.84: only the animation/style TAG feed — never
          // the real-film API search. A missing tag answers
          // 404 with unrelated suggestion cards; those cards
          // are not results, so 404 is an honest empty page.
          try {
            parseEpornerAnimationCards(
              fetchText(epornerTagUrl(slug, safePage)),
            )
          } catch (e: HttpStatusException) {
            if (e.code == 404) emptyList() else throw e
          }
        }
        else -> return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
    NetworkResult.Success(items)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

/**
 * Cross-section animation feed (work7, live 2026-12-10):
 * real-film tubes that also serve animation, each through
 * its own proven filter only — never the plain real-film
 * feed/search. Pornhub: category=hentai (30/30 exact
 * category on pages 1-2; its cartoon category is AI/real
 * mixed and 3d/2d are VR real film, so neither is used).
 * RedTube: tags[]=cartoon (37/40 exact tag, 40/40 animation
 * proof in list tags; tags[]=animation/hentai are real-mixed
 * and are not used). PornTrex: /categories/hentai/ listing
 * (its animation search is a real performer name). XNXX /
 * YouJizz / Tube8 have no clean category feed, so the feed
 * is the anchored "animation" search and the caller must
 * prove every candidate from detail tags before showing it
 * (sample proof: XNXX 8/12, YouJizz 11/12, Tube8 11/12 —
 * unproven candidates are dropped, never shown).
 * Items keep their real-film source identity; the caller
 * registers them as animation only.
 */
suspend fun SexVideoApiClient.fetchAnimationFeed(
  source: SexVideoSource,
  page: Int,
): NetworkResult<List<SexVideoItem>> {
  return try {
    val safePage = page.coerceAtLeast(1)
    val items =
      when (source) {
        SexVideoSource.PORNHUB ->
          pornhubSearch("", "hentai", safePage, ordering = "newest")
        SexVideoSource.REDTUBE ->
          redTubeSearch("", listOf("cartoon"), safePage)
        SexVideoSource.PORNTREX -> {
          val url =
            if (safePage <= 1) {
              "https://www.porntrex.com/categories/hentai/"
            } else {
              "https://www.porntrex.com/categories/hentai/$safePage/"
            }
          parsePornTrexCards(fetchText(url))
        }
        SexVideoSource.XNXX ->
          xNxxSearch("animation", emptyList(), safePage)
        SexVideoSource.YOUJIZZ -> youJizzSearch("animation", safePage)
        SexVideoSource.TUBE8 -> tube8Search("animation", safePage)
        // fix204 (matrix audit, live 2026-12-10): FPV animation
        // category is pure (24 cards/page, detail sample 12/12
        // Animation category); Thumbzilla cartoon category
        // likewise (31/page, 12/12). Category feed is the
        // server-side proof, like PornTrex hentai.
        SexVideoSource.FREEPORNVIDEOS ->
          parseFreePornVideosCards(
            fetchText(
              if (safePage <= 1) {
                "https://www.freepornvideos.xxx/categories/animation/"
              } else {
                "https://www.freepornvideos.xxx/categories/" +
                  "animation/$safePage/"
              },
            ),
          )
        SexVideoSource.THUMBZILLA ->
          parseThumbzillaCards(
            fetchText(
              "https://www.thumbzilla.com/categories/cartoon/" +
                "?page=$safePage",
            ),
          )
        else -> return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
    NetworkResult.Success(items)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

/**
 * Exact animation + category intersection. The include
 * filter only works for the fixed category vocabulary;
 * anything else is proved from detail tags by the caller.
 */
suspend fun SexVideoApiClient.fetchAnimationCategoryIntersection(
  categorySlug: String,
  page: Int,
): NetworkResult<List<SexVideoItem>> {
  return try {
    val slug = categorySlug.trim().trim('/').lowercase()
    if (slug.isBlank()) {
      return NetworkResult.Error(NetworkFailure.NotFound())
    }
    val safePage = page.coerceAtLeast(1)
    val base = epornerTagUrl("animation", safePage)
    val items =
      try {
        parseEpornerAnimationCards(
          fetchText(base + "?include=" + encode(slug)),
        )
      } catch (e: HttpStatusException) {
        if (e.code == 404) emptyList() else throw e
      }
    NetworkResult.Success(items)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

/**
 * 1.0.83: raw fuzzy site search for animation mode. The caller
 * applies strict title-token filtering; this wrapper only keeps
 * the query anchored to animation so real-film results are not
 * served as animation.
 */
suspend fun SexVideoApiClient.searchAnimation(
  source: SexVideoSource,
  query: String,
  page: Int,
): NetworkResult<List<SexVideoItem>> {
  return try {
    val safePage = page.coerceAtLeast(1)
    val anchored = ("animation " + query.trim()).trim()
    val items =
      when (source) {
        SexVideoSource.XVIDEOS -> {
          val url =
            "https://www.xvideos.com/?k=" + encode(anchored) +
              "&p=${(safePage - 1).coerceAtLeast(0)}"
          parseXVideosCards(fetchText(url), SexVideoSource.XVIDEOS)
        }
        SexVideoSource.XHAMSTER -> {
          val url =
            "https://xhamster.com/search/" + encode(anchored) +
              "?page=$safePage"
          parseXHamsterObjects(fetchText(url))
        }
        SexVideoSource.PORNHUB ->
          // Category-constrained search: hentai category is
          // the server-side animation proof (see
          // fetchAnimationFeed); list tags carry it too.
          pornhubSearch(query.trim(), "hentai", safePage)
        SexVideoSource.REDTUBE ->
          // Cartoon-tag-constrained search, same proof as
          // the feed; list tags carry the proof.
          redTubeSearch(query.trim(), listOf("cartoon"), safePage)
        SexVideoSource.PORNTREX ->
          // No category search on the site; "hentai <query>"
          // candidates still have to prove themselves from
          // detail categories in the caller.
          pornTrexSearch(("hentai " + query.trim()).trim(), safePage)
        SexVideoSource.XNXX ->
          xNxxSearch(anchored, emptyList(), safePage)
        SexVideoSource.YOUJIZZ -> youJizzSearch(anchored, safePage)
        SexVideoSource.TUBE8 -> tube8Search(anchored, safePage)
        // fix204: anchored search candidates; caller proves
        // animation from detail categories (FPV search sample
        // 8/8, Thumbzilla search weaker — unproven dropped).
        SexVideoSource.FREEPORNVIDEOS ->
          parseFreePornVideosCards(
            fetchText(
              "https://www.freepornvideos.xxx/search/" +
                encode(anchored.replace(' ', '-')) +
                if (safePage > 1) "/$safePage/" else "/",
            ),
          )
        SexVideoSource.THUMBZILLA ->
          parseThumbzillaCards(
            fetchText(
              "https://www.thumbzilla.com/search/?query=" +
                encode(anchored) + "&page=$safePage",
            ),
          )
        SexVideoSource.EPORNER -> {
          // 1.0.84: anchored slug search. The plain search
          // redirects to a tag page anyway, and the proven
          // AND form is "<query>-animation" (live 2026-12-07).
          // 404 = no such tag = no results (suggestion cards
          // on the 404 page are never parsed as results).
          val slug = epornerAnimationSlug(query)
          if (slug.isBlank()) {
            emptyList()
          } else {
            try {
              parseEpornerAnimationCards(
                fetchText(epornerTagUrl(slug, safePage)),
              )
            } catch (e: HttpStatusException) {
              if (e.code == 404) emptyList() else throw e
            }
          }
        }
        else -> return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
    NetworkResult.Success(items)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

/** 1.0.83: detail-page tags for animation blacklist/style checks. */
suspend fun SexVideoApiClient.fetchAnimationTags(item: SexVideoItem): NetworkResult<List<String>> {
  return try {
    if (item.source == SexVideoSource.PORNHUB) {
      return NetworkResult.Success(pornhubAnimationTags(item))
    }
    if (item.source == SexVideoSource.REDTUBE) {
      return NetworkResult.Success(redTubeAnimationTags(item))
    }
    if (item.source != SexVideoSource.XVIDEOS &&
      item.source != SexVideoSource.XHAMSTER &&
      item.source != SexVideoSource.EPORNER &&
      item.source != SexVideoSource.XNXX &&
      item.source != SexVideoSource.YOUJIZZ &&
      item.source != SexVideoSource.TUBE8 &&
      item.source != SexVideoSource.PORNTREX &&
      item.source != SexVideoSource.FREEPORNVIDEOS &&
      item.source != SexVideoSource.THUMBZILLA
    ) {
      return NetworkResult.Error(NetworkFailure.SourceUnavailable())
    }
    val html = fetchText(item.pageUrl)
    val doc = Jsoup.parse(html, item.pageUrl)
    val tags = LinkedHashSet<String>()
    if (item.source == SexVideoSource.EPORNER) {
      // 1.0.84: detail tags AND categories, slug words plus
      // link text, returned RAW — the caller blacklist-checks
      // them before any cleaning strips blocked tags.
      for (element in doc.select("li.vit-tag a[href], li.vit-category a[href]")) {
        val href = element.attr("href")
        val slug =
          href.substringAfter("/tag/", "")
            .ifBlank { href.substringAfter("/cat/", "") }
            .substringBefore("/")
            .substringBefore("?")
            .trim()
        if (slug.isNotBlank()) tags.add(slug.replace('-', ' '))
        val text = element.text().trim()
        if (text.isNotBlank() && text.length <= 60) tags.add(text)
      }
      return NetworkResult.Success(tags.toList())
    }
    // Cross-section tubes: scoped detail tags/categories
    // only (live 2026-12-10) — the generic /tags/ sweep
    // below would also collect sidebar/nav tags, which
    // could fake animation proof for a real video.
    val scopedSelector =
      when (item.source) {
        SexVideoSource.XNXX -> ".video-tags a.is-keyword"
        SexVideoSource.YOUJIZZ -> ".tag-list a[href^=/tags/]"
        SexVideoSource.TUBE8 -> "a.categories-tags"
        SexVideoSource.PORNTREX -> ".js-categories a.js-cat"
        // fix209: FPV detail categories are the btn_tag anchors
        // (live 2026-12-10: animation-category sample 8/8
        // carries Animation there, popular/network samples
        // 0/8 — the scoped list is the video's own, nav and
        // related-video categories use other classes).
        // Thumbzilla detail categories are the same Aylo
        // categories-tags bubbles as Tube8 (cartoon sample
        // 8/8 scoped Cartoon, home/channel samples 0/8).
        // fix267: FPV detail tags moved between the category
        // and tag routes; both btn_tag forms are the video's
        // own scoped list (nav/related use other classes).
        SexVideoSource.FREEPORNVIDEOS ->
          "a.btn_tag[href*=/categories/], a.btn_tag[href*=/tags/], " +
            ".video-tags a.btn_tag"
        SexVideoSource.THUMBZILLA -> "a.categories-tags"
        else -> null
      }
    if (scopedSelector != null) {
      for (element in doc.select(scopedSelector)) {
        val text = element.text().trim()
        if (text.isNotBlank() && text.length <= 60 &&
          !text.equals("Tags", ignoreCase = true)
        ) {
          tags.add(text)
        }
        // fix209: the href slug too (big-tits -> "big tits"),
        // so proof/genre matching sees the canonical form
        // even when the link text is a display variant.
        val href = element.attr("href")
        val slug =
          href.substringAfter("/categories/", "")
            .ifBlank { href.substringAfter("/category/", "") }
            .ifBlank { href.substringAfter("/tags/", "") }
            .substringBefore("/")
            .substringBefore("?")
            .trim()
        if (slug.isNotBlank() && slug.length <= 60) {
          tags.add(slug.replace('-', ' '))
        }
      }
      return NetworkResult.Success(tags.toList())
    }
    for (element in doc.select("a[href*=/tags/]")) {
      val href = element.absUrl("href").ifBlank { element.attr("href") }
      val slug =
        href.substringAfter("/tags/", "")
          .substringBefore("/")
          .substringBefore("?")
          .trim()
      if (slug.isNotBlank()) tags.add(slug.replace('-', ' '))
      val text = element.text().trim()
      if (text.isNotBlank() && text.length <= 60) tags.add(text)
    }
    if (item.source == SexVideoSource.XHAMSTER) {
      val tagRegex = Regex("/tags/([a-z0-9][a-z0-9-]*)")
      for (match in tagRegex.findAll(html)) {
        match.groupValues.getOrNull(1)?.let { tags.add(it.replace('-', ' ')) }
      }
    }
    NetworkResult.Success(tags.toList())
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}

/**
 * Raw detail tags+categories for one Pornhub animation item,
 * from the webmasters video_by_id API (live 2026-12-10) —
 * the same fields the list parser carries, refreshed so the
 * blacklist check at details/playback is real even for a
 * registry-restored card. Anti-bot HTML answers retry once,
 * like [pornhubSearch]; a still-unreadable answer falls back
 * to the item's own list tags, never to invented tags.
 */
private suspend fun SexVideoApiClient.pornhubAnimationTags(item: SexVideoItem): List<String> {
  val url =
    "https://www.pornhub.com/webmasters/video_by_id?id=" +
      encode(item.rawId)
  var body = fetchText(url)
  if (!body.trimStart().startsWith("{")) {
    body = fetchText(url)
  }
  if (!body.trimStart().startsWith("{")) return item.tags
  val video =
    JSONObject(body).optJSONObject("video") ?: return item.tags
  val tags = LinkedHashSet<String>()
  video.optJSONArray("tags")?.let { arr ->
    for (i in 0 until arr.length()) {
      arr.optJSONObject(i)?.optString("tag_name")
        ?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
    }
  }
  video.optJSONArray("categories")?.let { arr ->
    for (i in 0 until arr.length()) {
      arr.optJSONObject(i)?.optString("category")
        ?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
    }
  }
  return if (tags.isEmpty()) item.tags else tags.toList()
}

/**
 * Raw detail tags for one RedTube animation item, from the
 * getVideoById API (live 2026-12-10); falls back to the
 * item's own list tags when the API answer carries none.
 */
private suspend fun SexVideoApiClient.redTubeAnimationTags(item: SexVideoItem): List<String> {
  val url =
    "https://api.redtube.com/?data=redtube.Videos.getVideoById" +
      "&video_id=" + encode(item.rawId) + "&output=json"
  val body = fetchText(url)
  if (!body.trimStart().startsWith("{")) return item.tags
  val video =
    JSONObject(body).optJSONObject("video") ?: return item.tags
  val tags = LinkedHashSet<String>()
  video.optJSONArray("tags")?.let { arr ->
    for (i in 0 until arr.length()) {
      arr.optJSONObject(i)?.optString("tag_name")
        ?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
    }
  }
  return if (tags.isEmpty()) item.tags else tags.toList()
}

/**
 * 1.0.84: playable links for one Eporner ANIMATION item via the
 * real player path, proven live through the proxy 2026-12-07.
 * The MP4 in the page HTML (gvideo.eporner.com) is decorative
 * and 403s everywhere — it is never used here. Instead the
 * page EP.video.player vid/hash are exchanged at
 * /xhr/video/<vid> for signed MP4s (240p-1080p, capped at
 * 720p) plus an HLS master. The media token is IP-bound and
 * expires in ~2 h, so this resolves per play, never cached.
 * Real-film Eporner playback ([fetchVideoLinks]) is untouched
 * by this round.
 */
suspend fun SexVideoApiClient.fetchAnimationVideoLinks(
  item: SexVideoItem,
): NetworkResult<List<SexVideoLink>> {
  return try {
    if (item.source != SexVideoSource.EPORNER) {
      return NetworkResult.Error(NetworkFailure.SourceUnavailable())
    }
    val links = epornerAnimationVideoLinks(item)
    if (links.isEmpty()) {
      NetworkResult.Error(NetworkFailure.SourceUnavailable())
    } else {
      NetworkResult.Success(links)
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    NetworkResult.Error(mapFailure(e))
  }
}
