package com.example.data.remote.adult

/**
 * fix234: the separate «تازه‌ترین انیمیشن‌ها» row. Only the
 * proven-fresh sources (live check 2026-12-13: porn3dx,
 * rule34video, watchhentai, porntrex, redtube, xvideos) may
 * enter, and only with a REAL parsed publish date — an
 * undated card is never given a guessed date to fake a
 * global date sort; it simply stays in the diversity row.
 * (porntrex/xvideos cards currently reach this layer
 * undated, so they contribute only if/when a real date is
 * parsed for them; nothing is invented here.) Sorted by
 * publish date descending across sources, same dedupe /
 * per-series / AI caps as the diversity merge, same
 * already-verified (blacklist + animation proof) items —
 * no extra request, the row is cut from the same fan-out.
 * Unfiltered feed only: search keeps relevance order and
 * filters/channels keep their own listing order, so this
 * row never reorders a search or a filtered page. A date
 * in the future (clock/parse error) or older than
 * [AnimationApiClient.MAX_NEWEST_AGE_SECONDS] never enters: if every fresh
 * source is dead or stale the row hides instead of
 * calling old cards newest.
 */
internal fun AnimationApiClient.newestFreshItems(
  lists: List<List<AnimationItem>>,
  query: String,
  selected: List<AnimationVocabularyOption>,
  channels: Set<AdultChannelOption>,
  page: Int,
): List<AnimationItem> {
  // Home row only (page 1): section load-more pages keep
  // exactly their old shape and cost.
  if (page != 1 || query.isNotBlank() ||
    selected.isNotEmpty() || channels.isNotEmpty()
  ) {
    return emptyList()
  }
  val nowUnix = System.currentTimeMillis() / 1000L
  val dated =
    lists.flatten().filter { item ->
      val published = item.publishedAtUnix ?: return@filter false
      item.source in AnimationApiClient.FRESH_ANIMATION_SOURCES &&
        published <= nowUnix + AnimationApiClient.MAX_NEWEST_FUTURE_SECONDS &&
        published >= nowUnix - AnimationApiClient.MAX_NEWEST_AGE_SECONDS
    }
  if (dated.isEmpty()) return emptyList()
  val seenIds = HashSet<String>()
  val seenTitles = HashSet<String>()
  val seenStrongTitles = HashSet<String>()
  val seriesCounts = HashMap<String, Int>()
  var aiCount = 0
  val out = ArrayList<AnimationItem>()
  // Stable sort: equal dates keep source-list order.
  for (item in dated.sortedByDescending { it.publishedAtUnix }) {
    if (out.size >= AnimationApiClient.MAX_NEWEST_ROW_ITEMS) break
    val ai = isAiItem(item)
    if (ai && aiCount >= AnimationApiClient.MAX_AI_DEFAULT) continue
    val idKey =
      item.source.name + "|" + item.rawId.ifBlank { item.pageUrl }
    if (idKey in seenIds) continue
    val titleKey = AnimationBlacklist.normalize(item.title)
    if (titleKey.isNotBlank() && titleKey in seenTitles) continue
    val strongKey = strongTitleKey(item.title)
    if (strongKey.length >= 12 && strongKey in seenStrongTitles) {
      continue
    }
    val seriesKey =
      strongKey.split(' ').filter { it.isNotBlank() }
        .take(3).joinToString(" ")
    val seriesCount = seriesCounts[seriesKey] ?: 0
    if (seriesKey.isNotBlank() && seriesCount >= AnimationApiClient.MAX_PER_SERIES) {
      continue
    }
    seenIds.add(idKey)
    if (titleKey.isNotBlank()) seenTitles.add(titleKey)
    if (strongKey.length >= 12) seenStrongTitles.add(strongKey)
    if (seriesKey.isNotBlank()) {
      seriesCounts[seriesKey] = seriesCount + 1
    }
    if (ai) aiCount += 1
    out.add(item)
  }
  return out
}
