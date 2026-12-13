package com.example.data.remote.adult

import com.example.data.remote.common.AdultContentBlacklist
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource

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
  val isAiGenerated: Boolean = false,
  // fix240: same-title posters from the other sources the
  // merge deduped away, in merge order — the card tries
  // them sequentially when the kept poster fails to load.
  val posterAlternates: List<String> = emptyList(),
)

data class AnimationPage(
  val items: List<AnimationItem>,
  val hasMore: Boolean,
  // fix234: the separate newest row — only proven-fresh
  // sources, only items with a real parsed publish date,
  // globally date-sorted (see newestFreshItems). Empty for
  // search/filter/channel pages; the diversity merge in
  // [items] is byte-for-byte the old merge.
  val newest: List<AnimationItem> = emptyList(),
  // fix212: false when a source was cut/failed — the page
  // cache then keeps this only 60 s (see storePage).
  val complete: Boolean = true,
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
  private val sourceNames =
    setOf(
      "rule34video", "porn3dx", "rulevid", "xvideos", "xhamster",
      "hentaigasm", "watchhentai", "hentaimama", "eporner",
      "rule34tube", "rule34 tube",
      // Cross-section tubes (work7): their own names are
      // stripped from displayed tags like every other source.
      "pornhub", "redtube", "xnxx", "porntrex", "youjizz",
      "tube8", "freepornvideos", "thumbzilla",
    )

  fun normalize(value: String): String =
    AdultContentBlacklist.normalize(value)

  fun isBlockedText(value: String): Boolean =
    AdultContentBlacklist.isBlockedText(value)

  fun isBlockedTags(tags: List<String>): Boolean =
    AdultContentBlacklist.isBlockedTags(tags)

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
 * old route 2026-12-07. Eporner keeps its real-film identity
 * (StreamingSource.EPORNER) with the same separate-mode
 * isolation as XVideos/xHamster; rule34.tube is RULE34TUBE.
 * Work7 (live 2026-12-10): six more real-film tubes join
 * through their own animation filters only (Pornhub hentai
 * category, RedTube cartoon tag, PornTrex hentai category,
 * XNXX/YouJizz/Tube8 anchored animation search with detail-
 * tag proof) — see SexVideoApiClient.fetchAnimationFeed.
 * Each keeps its own StreamingSource identity, so animation
 * domain ids (source + pageUrl) never collide with another
 * source or with the same video in the real-film section.
 *
 * Every source is failure-isolated and time-capped; one dead
 * source contributes nothing instead of failing the row/search.
 * All traffic uses the shared streaming client, whose worker
 * interceptor routes the registered adult hosts through the
 * worker — there is no direct fallback here.
 */

