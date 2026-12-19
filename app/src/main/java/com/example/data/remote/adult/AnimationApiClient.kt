package com.example.data.remote.adult

import android.util.Base64
import com.example.data.remote.anilist.CoilImageConfig
import com.example.data.remote.common.AdultContentBlacklist
import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.normalizeQualityLabel
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

class AnimationApiClient(
  private val okHttpClient: OkHttpClient,
  private val sexVideo: SexVideoApiClient? = null,
  private val hentaigasm: HentaigasmApiClient? = null,
  private val watchHentai: WatchHentaiApiClient? = null,
  private val hentaiMama: HentaiMamaApiClient? = null,
  vocabularyCacheDir: File? = null,
) {
  private val vocabularyClient =
    AnimationVocabularyClient(okHttpClient, vocabularyCacheDir)

  // 1.0.88: speed. One merged page used to cost a fresh nine-source
  // fan-out on EVERY surface (home row, section page 1, search,
  // every load-more), and the page waited for the slowest source
  // up to its 20 s cap. Pages are now cached briefly in memory,
  // the next unfiltered page prefetches in the background, a
  // straggler source is cut once enough sources have answered,
  // and filter proof runs across sources in parallel with an
  // early stop instead of serially per source.
  private val pageCacheLock = Any()
  private val pageCache =
    LinkedHashMap<String, Pair<Long, AnimationPage>>()
  private val prefetchScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val prefetching = HashSet<String>()
  private val verifySemaphore = Semaphore(VERIFY_CONCURRENCY)

  internal data class SourcePage(
    val items: List<AnimationItem>,
    val rawCount: Int,
    val hasMore: Boolean,
    val servedOptionKeys: Set<String> = emptySet(),
    val animationProven: Boolean = true,
    val failed: Boolean = false,
  )

  suspend fun fetchFeed(
    page: Int,
    forceRefresh: Boolean = false,
    // Staged loading: merged snapshot per landed source.
    onPartial: ((AnimationPage) -> Unit)? = null,
    onTitlesUpdated: ((List<AnimationItem>) -> Unit)? = null,
  ): NetworkResult<AnimationPage> =
    fetchPage(
      query = "",
      selected = emptyList(),
      page = page,
      forceRefresh = forceRefresh,
      onPartial = onPartial,
      onTitlesUpdated = onTitlesUpdated,
    )

  suspend fun search(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((AnimationPage) -> Unit)? = null,
    onTitlesUpdated: ((List<AnimationItem>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<AnimationPage> =
    fetchPage(
      query = query.trim(),
      selected = selected,
      page = page,
      channels = channels,
      forceRefresh = forceRefresh,
      onPartial = onPartial,
      onTitlesUpdated = onTitlesUpdated,
    )

  /**
   * fix199 work8 + fix204: animation channel/creator
   * vocabulary — rule34video + rule34.tube model indexes
   * (the dedicated sources' creators) plus every cross-section
   * tube channel/model index reused from the sex-video
   * vocabulary (xHamster, Eporner, Pornhub, RedTube stars,
   * PornTrex, Tube8). Cached for the session; the filter
   * search runs locally over it, and live suggestions cover
   * the long tail (ChannelSuggest). YouJizz creators join via
   * live suggestions (letter index, no base vocabulary).
   * porn3dx creators, XNXX channels and the three
   * hentai sources have no proven server listing — not faked.
   */
  suspend fun channelVocabulary(): List<AdultChannelOption> {
    AdultChannelVocabularyCache.get("animation")?.let { return it }
    val lists =
      coroutineScope {
        listOf(
          async {
            channelVocabPart {
              parseModelIndex(
                fetchText("$RULE34VIDEO_BASE/models/", "$RULE34VIDEO_BASE/"),
                "RULE34VIDEO", "Rule34Video",
              )
            }
          },
          async {
            channelVocabPart {
              parseModelIndex(
                fetchText("$RULE34TUBE_BASE/models/", "$RULE34TUBE_BASE/"),
                "RULE34TUBE", "Rule34Tube",
              )
            }
          },
          async {
            channelVocabPart {
              sexVideo?.fetchChannelVocabulary()
                ?.filter {
                  // fix203/fix204: every cross-section tube
                  // channel/model index joins the animation
                  // vocabulary; their listings prove animation
                  // from detail tags in verifyCandidates, so a
                  // general channel's real film never leaks in.
                  it.sexVideoSource in ANIMATION_CHANNEL_SOURCES
                }
                ?.map {
                  AdultChannels.animationOption(
                    sourceName = it.sexVideoSource!!.name,
                    kind = it.kind,
                    slug = it.slug,
                    label = it.label,
                    sourceLabel = it.sourceLabel,
                  )
                }
                ?: emptyList()
            }
          },
        ).awaitAll()
      }
    val options = AdultChannels.clean(lists.flatten())
    AdultChannelVocabularyCache.put("animation", options)
    // fix203: rule34 model indexes keep growing in the
    // background (305 + 74 pages), never blocking the sheet.
    startAnimationChannelIndexGrowth(
      fetch = { url, referer -> fetchText(url, referer) },
      parse = { html, sourceName, sourceLabel ->
        parseModelIndex(html, sourceName, sourceLabel)
      },
    )
    return AdultChannelVocabularyCache.get("animation") ?: options
  }

  /** fix203: live model/channel suggestions for the filter. */
  suspend fun suggestChannels(
    query: String,
    onPart: ((List<AdultChannelOption>) -> Unit)? = null,
  ): List<AdultChannelOption> =
    suggestAnimationChannels(
      query, sexVideo,
      { url, referer -> fetchText(url, referer) },
      onPart,
    )

  private suspend fun channelVocabPart(
    block: suspend () -> List<AdultChannelOption>,
  ): List<AdultChannelOption> =
    try {
      withTimeoutOrNull(SOURCE_TIMEOUT_MS) { block() }
        ?: emptyList()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }

  internal fun parseModelIndex(
    html: String,
    sourceName: String,
    sourceLabel: String,
  ): List<AdultChannelOption> {
    val doc = Jsoup.parse(html)
    val bySlug = LinkedHashMap<String, AdultChannelOption>()
    for (link in doc.select("a[href]")) {
      val href = link.attr("href").trim()
      val markerAt = href.indexOf("/models/")
      if (markerAt < 0) continue
      val slug =
        href.substring(markerAt + "/models/".length)
          .substringBefore('/')
          .substringBefore('?')
          .substringBefore('#')
          .trim()
          .lowercase()
      if (slug.isBlank() || slug.all { it.isDigit() }) continue
      if (!slug.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
        continue
      }
      var label =
        AdultChannels.cleanLabel(
          link.selectFirst(".name")?.text()
            ?: link.selectFirst("img")?.attr("alt")
            ?: link.text(),
        )
      // The name block also carries the like/video count.
      label = label.replace(Regex("[0-9]+$"), "").trim()
      if (label.isBlank() || label.length < 2) {
        label = AdultChannels.prettifySlug(slug)
      }
      bySlug.getOrPut(slug) {
        AdultChannels.animationOption(
          sourceName = sourceName,
          kind = "model",
          slug = slug,
          label = label,
          sourceLabel = sourceLabel,
        )
      }
    }
    return bySlug.values.toList()
  }

  /**
   * One picked channel's listing as an animation source page.
   * Dedicated-source models are animation by construction;
   * cross-section tube channel/model pages are NOT (a general
   * channel mixes real film), so their items still prove
   * animation from detail tags in verifyCandidates, exactly
   * like the keyword-search candidates of those sources.
   */
  private suspend fun channelPage(
    channel: AdultChannelOption,
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val sourceName = channel.key.split(':').getOrNull(1).orEmpty()
    return when (sourceName) {
      "RULE34VIDEO" ->
        rule34VideoPage(query, selected, page, channel.slug)
      "RULE34TUBE" ->
        rule34TubePage(query, selected, page, channel.slug)
      in ANIMATION_CHANNEL_SOURCE_NAMES -> {
        val client = sexVideo
          ?: return SourcePage(emptyList(), 0, false, failed = true)
        val raw =
          client.fetchChannelPage(channel, page)
            .map { it.toAnimationItem() }
        SourcePage(
          items = filterByQuery(raw, query),
          rawCount = raw.size,
          hasMore = raw.isNotEmpty() && page < 200,
          animationProven = false,
        )
      }
      else -> SourcePage(emptyList(), 0, false)
    }
  }

  fun popularVocabulary(): List<AnimationVocabularyOption> =
    vocabularyClient.popularOptions()

  suspend fun searchVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    vocabularyClient.searchVocabulary(query)

  suspend fun suggestVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    vocabularyClient.suggest(query)

  private fun pageCacheKey(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): String =
    query.trim().lowercase() + "|" +
      selected.map { it.key }.sorted().joinToString(",") + "|" + page

  // fix212: Pair.first is the entry's EXPIRY — complete pages
  // keep 5 min, incomplete (cut/failed source) only 60 s.
  private fun cachedPage(key: String): AnimationPage? =
    synchronized(pageCacheLock) {
      val entry = pageCache[key] ?: return@synchronized null
      if (System.currentTimeMillis() >= entry.first) {
        pageCache.remove(key)
        null
      } else {
        entry.second
      }
    }

  private fun storePage(key: String, page: AnimationPage) {
    if (page.items.isEmpty()) return
    synchronized(pageCacheLock) {
      pageCache[key] =
        System.currentTimeMillis() +
          (if (page.complete) PAGE_CACHE_TTL_MS
          else INCOMPLETE_PAGE_TTL_MS) to page
      while (pageCache.size > MAX_CACHED_PAGES) {
        pageCache.remove(pageCache.keys.first())
      }
    }
  }

  /**
   * Warm the next unfiltered page in the background so section /
   * search load-more answers from cache. Filtered pages are not
   * prefetched: their proof fetches are the expensive part and
   * the user may never scroll. One prefetch per key at a time,
   * briefly delayed so posters of the visible page go first.
   */
  private fun prefetchNextPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    hasMore: Boolean,
  ) {
    if (CoilImageConfig.isDataSaverEnabled) return
    if (!hasMore || selected.isNotEmpty()) return
    val key = pageCacheKey(query, selected, page + 1)
    if (cachedPage(key) != null) return
    val started =
      synchronized(pageCacheLock) { prefetching.add(key) }
    if (!started) return
    prefetchScope.launch {
      try {
        delay(PREFETCH_DELAY_MS)
        fetchPage(
          query = query,
          selected = selected,
          page = page + 1,
          forceRefresh = false,
          prefetchNext = false,
        )
      } catch (_: Exception) {
        // Best effort only; the real load-more refetches.
      } finally {
        synchronized(pageCacheLock) { prefetching.remove(key) }
      }
    }
  }

  private suspend fun fetchPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channels: Set<AdultChannelOption> = emptySet(),
    forceRefresh: Boolean = false,
    prefetchNext: Boolean = true,
    onPartial: ((AnimationPage) -> Unit)? = null,
    onTitlesUpdated: ((List<AnimationItem>) -> Unit)? = null,
  ): NetworkResult<AnimationPage> {
    return try {
      val safePage = page.coerceAtLeast(1)
      val cleanSelected =
        selected.filter { !AnimationVocabulary.isBlocked(it) }
      val cacheKey =
        pageCacheKey(query, cleanSelected, safePage) + "|" +
          channels.map { it.key }.sorted().joinToString(",")
      if (!forceRefresh) {
        cachedPage(cacheKey)?.let { cached ->
          if (prefetchNext) {
            prefetchNextPage(query, cleanSelected, safePage, cached.hasMore)
          }
          // The cached page may predate its background title
          // pass: free fixes (session title cache included)
          // apply now, every still-weak title keeps
          // strengthening behind the shown cards.
          val (shown, shownNewest) = withContext(Dispatchers.Default) { cheapTitles(cached.items) to cheapTitles(cached.newest) }
          launchTitleFetches(shown + shownNewest, onTitlesUpdated)
          launchPosterFetches(shown + shownNewest, onTitlesUpdated)
          val refreshed =
            cached.copy(items = shown, newest = shownNewest)
          // fix212: re-storing an incomplete page would keep
          // pushing its 60 s expiry out on every hit.
          if (shown != cached.items && cached.complete) {
            storePage(cacheKey, refreshed)
          }
          return NetworkResult.Success(refreshed)
        }
      }
      val startedAtMs = System.currentTimeMillis()
      // Staged loading: each source is blacklist/filter
      // verified as soon as IT lands (the shared semaphore
      // inside verifyCandidates still bounds detail fetches),
      // so a merged snapshot of the landed sources can show
      // immediately — nothing unverified ever reaches a
      // snapshot. The final page is the same merge over all
      // nine sources.
      suspend fun verifiedSource(
        block: suspend () -> SourcePage,
      ): SourcePage {
        val sourcePage = capped(block)
        if (sourcePage.failed) return sourcePage
        return try {
          sourcePage.copy(
            items =
              verifyCandidates(
                items = sourcePage.items,
                required =
                  cleanSelected.filter {
                    it.key !in sourcePage.servedOptionKeys
                  },
                requireAnimationProof = !sourcePage.animationProven,
              ),
          )
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          // One source's proof failure drops that source,
          // never the whole page/snapshot.
          sourcePage.copy(items = emptyList(), failed = true)
        }
      }
      val pages =
        coroutineScope {
          // fix199 work8: picked channels replace the nine-
          // source fan-out with exactly those channels'
          // listings (union); every item still passes the
          // same blacklist/filter verification.
          val deferreds =
            if (channels.isNotEmpty()) {
              channels.map { channel ->
                async {
                  verifiedSource {
                    channelPage(channel, query, cleanSelected, safePage)
                  }
                }
              }
            } else {
            listOf(
              async { verifiedSource { rule34VideoPage(query, cleanSelected, safePage) } },
              async { verifiedSource { porn3dxPage(query, cleanSelected, safePage) } },
              // rulevid is out of the feed/search merge until it is
              // proved again; old registered items still open below.
              async { verifiedSource { rule34TubePage(query, cleanSelected, safePage) } },
              async { verifiedSource { xVideosPage(query, cleanSelected, safePage) } },
              async { verifiedSource { xHamsterPage(query, cleanSelected, safePage) } },
              async { verifiedSource { epornerPage(query, cleanSelected, safePage) } },
              async { verifiedSource { hentaigasmPage(query, cleanSelected, safePage) } },
              async { verifiedSource { watchHentaiPage(query, cleanSelected, safePage) } },
              async { verifiedSource { hentaiMamaPage(query, cleanSelected, safePage) } },
              // Work7 cross-section tubes, added beside the
              // existing sources (never replacing one); each
              // is failure-isolated like the rest.
              async { verifiedSource { tubeAnimationPage(SexVideoSource.PORNHUB, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.REDTUBE, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.PORNTREX, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.XNXX, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.YOUJIZZ, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.TUBE8, query, cleanSelected, safePage) } },
              // fix204 matrix audit: FPV animation category and
              // Thumbzilla cartoon category proved pure live.
              async { verifiedSource { tubeAnimationPage(SexVideoSource.FREEPORNVIDEOS, query, cleanSelected, safePage) } },
              async { verifiedSource { tubeAnimationPage(SexVideoSource.THUMBZILLA, query, cleanSelected, safePage) } },
            )
            }
          var emittedDone = 0
          // 1.0.88: do not let one hung source hold the whole
          // page hostage. Once the soft deadline passes with
          // enough sources and items in hand, stragglers are cut
          // (they count as failed for this page, exactly like a
          // timeout before). The hard deadline is the old
          // per-source cap, so a slow-but-complete page still
          // arrives whole when few sources answered.
          while (true) {
            val ready = deferreds.filter { it.isCompleted }
            if (ready.size == deferreds.size) break
            val elapsedMs = System.currentTimeMillis() - startedAtMs
            // Fetch itself is capped at SOURCE_TIMEOUT_MS;
            // verification gets a grace window after it, like
            // when proof ran after the fan-out.
            if (elapsedMs >= SOURCE_TIMEOUT_MS + 10_000L) break
            if (onPartial != null && ready.size > emittedDone) {
              val primaryReady =
                deferreds.firstOrNull()?.let {
                  it.isCompleted &&
                    !it.isCancelled &&
                    it.await().items.isNotEmpty()
                } == true
              val readyItems =
                ready.sumOf {
                  if (it.isCancelled) 0 else it.await().items.size
                }
              val firstDue =
                emittedDone == 0 &&
                  readyItems > 0 &&
                  (primaryReady ||
                    ready.size >= 3 ||
                    elapsedMs >= FIRST_SNAPSHOT_MS)
              if (firstDue || emittedDone > 0) {
                emittedDone = ready.size
                val snapshotLists =
                  deferreds.map { deferred ->
                    if (
                      deferred.isCompleted && !deferred.isCancelled
                    ) {
                      deferred.await().items
                    } else {
                      emptyList()
                    }
                  }
                val snapshotPage = withContext(Dispatchers.Default) {
                    val snapshotMerged = mergePages(lists = snapshotLists, query = query, aiSelected = cleanSelected.any { it.key == "ai-generated" })
                    if (snapshotMerged.isEmpty()) { null
                    } else { AnimationPage(items = cheapTitles(snapshotMerged).take(MAX_MERGED_PAGE_ITEMS), hasMore = true,
                        newest = cheapTitles(newestFreshItems(snapshotLists, query, cleanSelected, channels, safePage),
                          ),
                      ) } }
                if (snapshotPage != null) { onPartial(snapshotPage)
                }
              }
            }
            if (elapsedMs >= SOFT_DEADLINE_MS &&
              ready.size >= MIN_SOURCES_SOFT_DEADLINE
            ) {
              val readyItems =
                ready.sumOf { it.await().items.size }
              if (readyItems >= MIN_ITEMS_SOFT_DEADLINE) break
            }
            delay(DEADLINE_POLL_MS)
          }
          deferreds.forEach { if (!it.isCompleted) it.cancel() }
          deferreds.map { deferred ->
            if (deferred.isCompleted && !deferred.isCancelled) {
              deferred.await()
            } else {
              SourcePage(emptyList(), 0, false, failed = true)
            }
          }
        }
      if (pages.all { it.failed }) {
        return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
      // Free title fixes over the whole merge first (a
      // blocked slug still drops its card and the page
      // backfills), cap to the shown page, then EVERY weak
      // title left on it strengthens in the background.
      val (shown, shownNewest) = withContext(Dispatchers.Default) {
          val merged = mergePages(lists = pages.map { it.items }, query = query, aiSelected = cleanSelected.any { it.key == "ai-generated" })
          cheapTitles(merged).take(MAX_MERGED_PAGE_ITEMS) to cheapTitles(newestFreshItems(pages.map { it.items }, query, cleanSelected, channels, safePage)) }
      launchTitleFetches(shown + shownNewest, onTitlesUpdated)
      launchPosterFetches(shown + shownNewest, onTitlesUpdated)
      val resultPage =
        AnimationPage(
          items = shown,
          hasMore = pages.any { !it.failed && it.rawCount > 0 && it.hasMore },
          complete = pages.none { it.failed },
          newest = shownNewest,
        )
      storePage(cacheKey, resultPage)
      if (prefetchNext && channels.isEmpty()) {
        prefetchNextPage(query, cleanSelected, safePage, resultPage.hasMore)
      }
      NetworkResult.Success(resultPage)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }


  // Title strengthening (see AdultTitles): free fixes from a
  // fuller same-page duplicate or the URL slug first; then
  // EVERY still-weak title on the shown page — no per-page
  // cap — gets a details fetch in the background: display
  // order first (visible cards first), a shared semaphore
  // bounds the worker traffic, each fetch is timed out, and
  // results (negative too) are cached for the session. The
  // page returns at once; strengthened cards stream back
  // through onTitlesUpdated in small batches, so loading
  // and scrolling never wait on titles. A slug that itself
  // carries a blocked term drops the item: the slug is the
  // real title the card hid. Every candidate still passes
  // the shared blacklist before use.
  private val titleCacheLock = Any()
  private val titleCache = LinkedHashMap<String, String>()
  private val titleScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val titleSemaphore = Semaphore(TITLE_FETCH_CONCURRENCY)

  // Session title cache key: source + pageUrl. A bare pageUrl
  // key let one section/source's strengthened title land on
  // another card sharing the URL shape, and a blank pageUrl
  // would have shared one slot across every blank-url card.
  private fun titleCacheKey(item: AnimationItem): String? =
    item.pageUrl.takeIf { it.isNotBlank() }
      ?.let { item.source.name + "|" + it }

  private fun cachedTitle(item: AnimationItem): String? {
    val key = titleCacheKey(item) ?: return null
    return synchronized(titleCacheLock) {
      titleCache[key]?.takeIf { it.isNotBlank() }
    }
  }

  private fun cheapTitles(
    items: List<AnimationItem>,
  ): List<AnimationItem> {
    val candidates = items.map { it.title }
    return items.mapNotNull { item ->
      if (!AdultTitles.isWeak(item.title)) return@mapNotNull item
      val slug = AdultTitles.slugTitle(item.pageUrl)
      if (AdultTitles.isBlockedCandidate(slug)) {
        return@mapNotNull null
      }
      val candidate =
        listOfNotNull(
          cachedTitle(item),
          AdultTitles.prefixBorrow(item.title, candidates),
          slug,
        ).firstOrNull { !AdultTitles.isBlockedCandidate(it) }
      val better = AdultTitles.better(item.title, candidate)
      if (better != item.title) item.copy(title = better) else item
    }.map { item ->
      // fix218: free fix — session-cached RedTube poster
      // (see launchPosterFetches).
      if (item.source == StreamingSource.REDTUBE &&
        item.posterUrl.isNullOrBlank()
      ) {
        cachedPoster(item)?.let { item.copy(posterUrl = it) }
          ?: item
      } else {
        item
      }
    }
  }

  /**
   * Background pass over [cheap] (free fixes already
   * applied): every still-weak title is fetched, display
   * order first, and improved cards stream back through
   * [onTitlesUpdated] in batches. Already-cached results,
   * positive or negative, never cost another request.
   */
  private fun launchTitleFetches(
    cheap: List<AnimationItem>,
    onTitlesUpdated: ((List<AnimationItem>) -> Unit)?,
  ) {
    val weak =
      cheap.filter { AdultTitles.isWeak(it.title) }
        .distinctBy { titleCacheKey(it) }
        .filter { item ->
          val key = titleCacheKey(item)
          key != null &&
            synchronized(titleCacheLock) { key !in titleCache }
        }
    if (weak.isEmpty()) return
    titleScope.launch {
      val pending = ArrayList<AnimationItem>()
      val pendingLock = Any()
      fun flush() {
        val batch =
          synchronized(pendingLock) {
            val copy = pending.toList()
            pending.clear()
            copy
          }
        if (batch.isNotEmpty()) {
          runCatching { onTitlesUpdated?.invoke(batch) }
        }
      }
      // Batch the card patches: one UI update per flush
      // window instead of one per fetched title.
      val flusher =
        launch {
          while (isActive) {
            delay(TITLE_FLUSH_MS)
            flush()
          }
        }
      try {
        coroutineScope {
          weak.map { item ->
            async {
              // Launched in display order; the semaphore
              // hands permits out in that order, so the
              // visible top of the page strengthens first
              // and later pages queue behind earlier ones.
              val candidate =
                titleSemaphore.withPermit {
                  fetchDetailsTitle(item)
                }?.takeIf { !AdultTitles.isBlockedCandidate(it) }
              val better =
                AdultTitles.better(item.title, candidate)
              if (better != item.title) {
                synchronized(pendingLock) {
                  pending.add(item.copy(title = better))
                }
              }
            }
          }.awaitAll()
        }
      } catch (_: CancellationException) {
        // Background pass only; cached results stay usable.
      } finally {
        flusher.cancel()
        flush()
      }
    }
  }

  // fix218: RedTube poster enrichment, animation twin of
  // SexVideoApiClient.launchPosterFetches. API thumb is
  // the broken `videos//original` template (nulled at
  // parse); details og:image is a healthy signed
  // pix-cdn77.rdtcdn URL (live 2026-12-12; Coil sends the
  // redtube Referer). Session cache, shared semaphore,
  // display order, batched patches, page never waits.
  // Only posterless RedTube cards qualify.
  private val posterCacheLock = Any()
  private val posterCache = LinkedHashMap<String, String>()

  private fun cachedPoster(item: AnimationItem): String? {
    val key = titleCacheKey(item) ?: return null
    return synchronized(posterCacheLock) {
      posterCache[key]?.takeIf { it.isNotBlank() }
    }
  }

  private fun launchPosterFetches(
    cheap: List<AnimationItem>,
    onTitlesUpdated: ((List<AnimationItem>) -> Unit)?,
  ) {
    if (sexVideo == null) return
    val posterless =
      cheap.filter {
        it.source == StreamingSource.REDTUBE &&
          it.posterUrl.isNullOrBlank()
      }.distinctBy { titleCacheKey(it) }
        .filter { item ->
          val key = titleCacheKey(item)
          key != null &&
            synchronized(posterCacheLock) { key !in posterCache }
        }
    if (posterless.isEmpty()) return
    titleScope.launch {
      val pending = ArrayList<AnimationItem>()
      val pendingLock = Any()
      fun flush() {
        val batch =
          synchronized(pendingLock) {
            val copy = pending.toList()
            pending.clear()
            copy
          }
        if (batch.isNotEmpty()) {
          runCatching { onTitlesUpdated?.invoke(batch) }
        }
      }
      val flusher =
        launch {
          while (isActive) {
            delay(TITLE_FLUSH_MS)
            flush()
          }
        }
      try {
        coroutineScope {
          posterless.map { item ->
            async {
              val poster =
                titleSemaphore.withPermit {
                  fetchPagePoster(item)
                }
              if (poster != null) {
                synchronized(pendingLock) {
                  pending.add(item.copy(posterUrl = poster))
                }
              }
            }
          }.awaitAll()
        }
      } catch (_: CancellationException) {
        // Background pass only; cached results stay usable.
      } finally {
        flusher.cancel()
        flush()
      }
    }
  }

  /** Details-page og:image, validated like a parse-time thumb. */
  private suspend fun fetchPagePoster(item: AnimationItem): String? {
    val client = sexVideo ?: return null
    val cacheKey = titleCacheKey(item)
    if (cacheKey != null) {
      synchronized(posterCacheLock) {
        posterCache[cacheKey]?.let {
          return it.takeIf { poster -> poster.isNotBlank() }
        }
      }
    }
    // Transient failure must not negative-cache for the
    // session; only a fetched page with no valid og:image.
    var fetched = false
    val poster =
      try {
        withTimeoutOrNull(TITLE_FETCH_TIMEOUT_MS) {
          val html =
            fetchText(item.pageUrl, "https://www.redtube.com/")
          fetched = true
          val doc = Jsoup.parse(html, item.pageUrl)
          client.validThumbUrl(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    if (cacheKey != null && (poster != null || fetched)) {
      synchronized(posterCacheLock) {
        posterCache[cacheKey] = poster.orEmpty()
        while (posterCache.size > MAX_CACHED_TITLES) {
          posterCache.remove(posterCache.keys.first())
        }
      }
    }
    return poster
  }

  /**
   * Details-page title through the existing fetchDetails —
   * its blacklist checks on title + detail tags stay in
   * force, so a blocked item never gains a shown title here.
   */
  private suspend fun fetchDetailsTitle(
    item: AnimationItem,
  ): String? {
    val cacheKey = titleCacheKey(item)
    if (cacheKey != null) {
      synchronized(titleCacheLock) {
        titleCache[cacheKey]?.let {
          return it.takeIf { title -> title.isNotBlank() }
        }
      }
    }
    val title =
      try {
        verifySemaphore.withPermit {
          withTimeoutOrNull(TITLE_FETCH_TIMEOUT_MS) {
            when (val result = fetchDetails(item)) {
              is NetworkResult.Success ->
                AdultTitles.cleanPageTitle(result.data.item.title)
                  ?: result.data.item.title.trim()
                    .takeIf { !AdultTitles.isWeak(it) }
              is NetworkResult.Error -> null
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    if (cacheKey != null && title != null) {
      synchronized(titleCacheLock) {
        titleCache[cacheKey] = title
        while (titleCache.size > MAX_CACHED_TITLES) {
          titleCache.remove(titleCache.keys.first())
        }
      }
    }
    return title
  }

  internal suspend fun capped(block: suspend () -> SourcePage): SourcePage {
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
   * Options a source could not serve server-side are proven
   * from detail tags. Candidates whose list tags already prove
   * everything skip the detail fetch; the rest are verified in
   * small parallel chunks and dropped when proof is missing —
   * never faked. Fuzzy tube search also has to prove the item
   * is animation at all, so real film cannot leak in.
   */
  internal suspend fun verifyCandidates(
    items: List<AnimationItem>,
    required: List<AnimationVocabularyOption>,
    requireAnimationProof: Boolean,
  ): List<AnimationItem> {
    val clean =
      items.filter {
        !AnimationBlacklist.isBlockedText(it.title) &&
          !AnimationBlacklist.isBlockedTags(it.tags)
      }
    if (required.isEmpty() && !requireAnimationProof) return clean
    val out = ArrayList<AnimationItem>()
    for (chunk in clean.take(MAX_VERIFY_CANDIDATES).chunked(VERIFY_CHUNK_SIZE)) {
      // 1.0.88: the merge takes at most MAX_PER_SOURCE per source
      // (backfill only when the page is thin), so proving far
      // beyond the target is wasted detail fetches. Stop once
      // enough candidates are proven; order is preserved.
      if (out.size >= VERIFY_TARGET) break
      val checked =
        coroutineScope {
          chunk.map { item ->
            async {
              if (matchesRequired(item, required, requireAnimationProof)) {
                item
              } else {
                verifySemaphore.withPermit {
                  when (val details = fetchDetails(item)) {
                    is NetworkResult.Success ->
                      details.data.item.takeIf {
                        matchesRequired(it, required, requireAnimationProof)
                      }
                    is NetworkResult.Error -> null
                  }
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
    required: List<AnimationVocabularyOption>,
    requireAnimationProof: Boolean,
  ): Boolean =
    (!requireAnimationProof || hasAnimationProof(item)) &&
      required.all { option -> matchesOption(item, option) }

  private fun hasAnimationProof(item: AnimationItem): Boolean {
    val forms =
      listOf(
        "animation", "animated", "cartoon", "cartoons", "3d",
        "2d", "mmd", "sfm", "source filmmaker", "blender",
        "hentai", "anime", "animacion", "ai generated",
      )
    return item.tags.any { tag ->
      val normalized = AnimationBlacklist.normalize(tag)
      forms.any { form -> " $form " in " $normalized " }
    }
  }

  private fun matchesOption(
    item: AnimationItem,
    option: AnimationVocabularyOption,
  ): Boolean {
    val wanted =
      option.proofForms
        .map { AnimationBlacklist.normalize(it) }
        .filter { it.isNotBlank() }
        .toSet()
    if (wanted.isEmpty()) return false
    val tagForms =
      item.tags.map { AnimationBlacklist.normalize(it) }
    if (tagForms.any { tag ->
        wanted.any { form -> tag == form || " $form " in " $tag " }
      }
    ) {
      return true
    }
    // Style/franchise/character names in the title are real
    // proof; ordinary genres must come from tags, never from a
    // title word that happens to match.
    if (option.group == AnimationVocabularyGroup.STYLE ||
      option.group == AnimationVocabularyGroup.FRANCHISE ||
      option.group == AnimationVocabularyGroup.CHARACTER
    ) {
      val title = AnimationBlacklist.normalize(item.title)
      return wanted.any { form -> " $form " in " $title " }
    }
    return false
  }

  internal fun isAiItem(item: AnimationItem): Boolean {
    if (item.isAiGenerated) return true
    val forms = listOf("ai generated", "ai porn", "ai animation")
    val haystacks = listOf(item.title) + item.tags
    return haystacks.any { text ->
      val normalized = AnimationBlacklist.normalize(text)
      forms.any { form -> " $form " in " $normalized " }
    }
  }

  internal fun strongTitleKey(title: String): String {
    val stop =
      setOf(
        "episode", "ep", "part", "chapter", "volume", "vol",
        "season", "hd", "full", "video", "animation", "animated",
        "3d", "2d", "1080p", "720p", "480p", "4k", "60fps",
      )
    val tokens =
      AnimationBlacklist.normalize(title)
        .split(' ')
        .filter { it.isNotBlank() && it !in stop }
        .dropLastWhile { token ->
          token.all { it.isDigit() } &&
            (token.length <= 3 || token.toIntOrNull() in 1990..2099)
        }
    return tokens.joinToString(" ")
  }

  /**
   * Diverse merge: round-robin interleaving with a per-source
   * share cap, stronger dedupe (id, exact title, strong title
   * and a per-series cap), and an AI cap in the default feed.
   * No global date sort — undated sources keep their share.
   * Caps backfill only when the page would otherwise be thin.
   */
  private fun mergePages(
    lists: List<List<AnimationItem>>,
    query: String,
    aiSelected: Boolean,
  ): List<AnimationItem> {
    val seenIds = HashSet<String>()
    val keptTitle = HashMap<String, Int>()
    val keptStrong = HashMap<String, Int>()
    val seriesCounts = HashMap<String, Int>()
    val sourceCounts = HashMap<StreamingSource, Int>()
    val out = ArrayList<AnimationItem>()
    var aiCount = 0
    fun tryAdd(
      item: AnimationItem,
      sourceCap: Int,
      aiCap: Int,
    ): Boolean {
      val idKey = item.source.name + "|" + item.rawId.ifBlank { item.pageUrl }
      if (idKey in seenIds) return false
      val tk = AnimationBlacklist.normalize(item.title)
      val sk = strongTitleKey(item.title)
      val keptIdx = (if (tk.isNotBlank()) keptTitle[tk] else null)
        ?: if (sk.length >= 12) keptStrong[sk] else null
      if (keptIdx != null) {
        val kept = out[keptIdx]
        val gift = (listOfNotNull(item.posterUrl) + item.posterAlternates)
          .filter { it.isNotBlank() && it != kept.posterUrl }
        if (gift.isNotEmpty()) out[keptIdx] = kept.copy(
          posterAlternates = (kept.posterAlternates + gift).distinct())
        return false
      }
      val sourceCount = sourceCounts[item.source] ?: 0
      if (sourceCount >= sourceCap) return false
      val ai = isAiItem(item)
      if (ai && !aiSelected && aiCount >= aiCap) return false
      val seriesKey =
        sk.split(' ').filter { it.isNotBlank() }
          .take(3).joinToString(" ")
      val seriesCount = seriesCounts[seriesKey] ?: 0
      if (seriesKey.isNotBlank() && seriesCount >= MAX_PER_SERIES) {
        return false
      }
      seenIds.add(idKey)
      if (tk.isNotBlank()) keptTitle[tk] = out.size
      if (sk.length >= 12) keptStrong[sk] = out.size
      if (seriesKey.isNotBlank()) {
        seriesCounts[seriesKey] = seriesCount + 1
      }
      sourceCounts[item.source] = sourceCount + 1
      if (ai) aiCount += 1
      out.add(item)
      return true
    }

    fun roundRobin(sourceCap: Int, aiCap: Int) {
      val maxSize = lists.maxOfOrNull { it.size } ?: 0
      for (index in 0 until maxSize) {
        for (list in lists) {
          list.getOrNull(index)?.let { tryAdd(it, sourceCap, aiCap) }
        }
      }
    }

    roundRobin(MAX_PER_SOURCE, MAX_AI_DEFAULT)
    if (out.size < MAX_MERGED_PAGE_ITEMS) {
      roundRobin(Int.MAX_VALUE, MAX_AI_DEFAULT)
    }
    if (out.size < MIN_MERGED_PAGE_ITEMS) {
      roundRobin(Int.MAX_VALUE, Int.MAX_VALUE)
    }
    val tokens = queryTokens(query)
    if (tokens.isEmpty()) {
      // fix236: blank search/feed sorts freshest first
      // (dateless = page median, ordering only); the
      // per-source caps above kept the mix diverse.
      val nowSec = System.currentTimeMillis() / 1000L
      val dates =
        out.mapNotNull {
          it.publishedAtUnix?.takeIf { d -> d in 1..nowSec + 86_400L }
        }.sorted()
      if (dates.isEmpty()) return out
      val median = dates[dates.size / 2]
      return out.sortedByDescending {
        it.publishedAtUnix?.takeIf { d -> d in 1..nowSec + 86_400L }
          ?: median
      }
    }
    // fix236: typed search — relevance, then freshness.
    val nq = TitleNormalizer.normalizeSearchText(query)
    return TitleNormalizer.rankByRelevanceThenFreshness(
      out,
      score = { TitleNormalizer.scoreNormalized(normalizedQuery = nq, normalizedTitle = TitleNormalizer.normalizeSearchText(it.title), rawQuery = query,
          rawTitle = it.title) },
      dateEpochSec = { it.publishedAtUnix },
    )
  }


  // Dedicated animation sources

  internal suspend fun rule34VideoPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channelSlug: String? = null,
  ): SourcePage {
    val categoryIds =
      mapOf(
        "3d" to 199,
        "2d" to 214,
        "mmd" to 92,
        "blender" to 8610,
        "sfm" to 8614,
      )
    val slugs =
      selected.mapNotNull { option ->
        option.rule34VideoSlug?.takeIf { it.isNotBlank() }
          ?.let { option to it }
      }
    val allHaveSlugs = slugs.size == selected.size
    val served =
      when {
        // fix208: a model listing (channelSlug) serves NO
        // genre by itself — the picked genre still has to be
        // proven per item, like rule34.tube. Claiming it
        // served let every model video through the filter.
        channelSlug != null -> emptySet()
        selected.isEmpty() -> emptySet()
        // Only a real /tags/ or /categories/ listing (single
        // option, no query) proves that option server-side.
        // KVS search merely generates candidates: a slug in
        // the search terms proves nothing about a card, so
        // every other selected option is proven per item
        // from its detail tags in verifyCandidates.
        query.isBlank() && selected.size == 1 && allHaveSlugs ->
          setOf(selected.first().key)
        else -> emptySet()
      }
    val url =
      when {
        channelSlug != null ->
          if (page <= 1) "$RULE34VIDEO_BASE/models/$channelSlug/"
          else "$RULE34VIDEO_BASE/models/$channelSlug/$page/"
        query.isBlank() && selected.isEmpty() ->
          if (page <= 1) "$RULE34VIDEO_BASE/latest-updates/"
          else "$RULE34VIDEO_BASE/latest-updates/$page/"
        query.isBlank() && selected.size == 1 && allHaveSlugs -> {
          val option = selected.first()
          val slug = slugs.first().second
          val kind = if (option.rule34VideoIsCategory) "categories" else "tags"
          if (page <= 1) "$RULE34VIDEO_BASE/$kind/$slug/"
          else "$RULE34VIDEO_BASE/$kind/$slug/$page/"
        }
        else -> {
          val terms =
            (listOf(query) + selected.map { option ->
              option.rule34VideoSlug ?: option.label
            }).filter { it.isNotBlank() }
              .joinToString("+") { encodePathSegment(it) }
          val base =
            if (page <= 1) "$RULE34VIDEO_BASE/search/$terms/"
            else "$RULE34VIDEO_BASE/search/$terms/$page/"
          val ids = selected.mapNotNull { categoryIds[it.key] }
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
      servedOptionKeys = served,
    )
  }

  internal suspend fun porn3dxPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val knownTagIds =
      mapOf(
        "3d" to 404L,
        "2d" to 5807L,
        "mmd" to 2705L,
        "sfm" to 1564L,
        "blender" to 535L,
      )
    val served = mutableSetOf<String>()
    val url =
      when {
        selected.size > 1 -> {
          // No server-side multi-tag AND exists here, and feed
          // items carry no tag list to prove one client-side.
          // Stepping aside beats serving an OR search as AND.
          return SourcePage(emptyList(), 0, false)
        }
        selected.size == 1 -> {
          val option = selected.first()
          val tagId =
            option.porn3dxTagId ?: knownTagIds[option.key]
              ?: vocabularyClient.resolvePorn3dxTagId(option)
          if (tagId != null) {
            served.add(option.key)
            "$PORN3DX_BASE/api/explore?tagId=$tagId" +
              "&sort=latest&type=video&page=$page"
          } else {
            // Unresolved tag: text search candidates, with the
            // selected option still to prove from details.
            val terms =
              listOf(query, option.label)
                .filter { it.isNotBlank() }.joinToString(" ")
            "$PORN3DX_BASE/api/search/posts?q=" + encodeQuery(terms) +
              "&sort=latest&type=video&page=$page"
          }
        }
        query.isNotBlank() ->
          "$PORN3DX_BASE/api/search/posts?q=" + encodeQuery(query) +
            "&sort=latest&type=video&page=$page"
        else ->
          "$PORN3DX_BASE/api/explore?sort=latest&type=video&page=$page"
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
            isAiGenerated = obj.optBoolean("isAi", false),
          ),
        )
      }
    }
    return SourcePage(
      items = filterByQuery(items, query),
      rawCount = array?.length() ?: items.size,
      hasMore = root.optBoolean("hasMore", items.size >= 30),
      servedOptionKeys = served,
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
  internal suspend fun rule34TubePage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channelSlug: String? = null,
  ): SourcePage {
    val slugs =
      selected.mapNotNull { option ->
        option.rule34TubeSlug?.takeIf { it.isNotBlank() }
          ?.let { option to it }
      }
    val allHaveSlugs = slugs.size == selected.size
    val url: String
    val ajax: Boolean
    val served: Set<String>
    when {
      channelSlug != null -> {
        url =
          if (page <= 1) "$RULE34TUBE_BASE/models/$channelSlug/"
          else "$RULE34TUBE_BASE/models/$channelSlug/$page/"
        ajax = false
        served = emptySet()
      }
      query.isBlank() && selected.isEmpty() -> {
        url =
          if (page <= 1) "$RULE34TUBE_BASE/latest-updates/"
          else "$RULE34TUBE_BASE/latest-updates/$page/"
        ajax = false
        served = emptySet()
      }
      query.isBlank() && selected.size == 1 && allHaveSlugs -> {
        val option = selected.first()
        val slug = slugs.first().second
        val kind = if (option.rule34TubeIsCategory) "categories" else "tags"
        url =
          if (page <= 1) "$RULE34TUBE_BASE/$kind/$slug/"
          else "$RULE34TUBE_BASE/$kind/$slug/$page/"
        ajax = false
        served = setOf(option.key)
      }
      else -> {
        val terms =
          (listOf(query) + selected.map { option ->
            option.rule34TubeSlug ?: option.label
          }).filter { it.isNotBlank() }.distinct()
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
        // Search only generates candidates: a slug in the
        // search terms proves nothing about a card (cards
        // carry no tags), so no option is served here —
        // every selected option is proven per item from
        // its detail tags in verifyCandidates.
        served = emptySet()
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
      servedOptionKeys = served,
    )
  }

  // Animation-tag feeds of the real-film sources (separate mode)

  private fun selectedStyle(
    selected: List<AnimationVocabularyOption>,
    slugs: Map<String, String>,
  ): Pair<AnimationVocabularyOption, String>? =
    selected.firstNotNullOfOrNull { option ->
      slugs[option.key]?.let { slug -> option to slug }
    }

  /**
   * Real-film tubes serve Animation only through an
   * animation/style tag feed, an exact category intersection,
   * or fuzzy search whose candidates still have to prove
   * animation + every selected option from detail tags.
   */
  internal suspend fun xVideosPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        "3d" to "3d-animation",
        "mmd" to "mmd",
        "2d" to "2d",
        "sfm" to "sfm",
        "blender" to "blender",
        "game-parody" to "game-animation",
      )
    val style = selectedStyle(selected, slugs)
    val result =
      if (query.isBlank()) {
        client.fetchAnimationTag(
          SexVideoSource.XVIDEOS,
          style?.second ?: "animation",
          page,
        )
      } else {
        val anchored =
          listOf(query, style?.first?.label.orEmpty())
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
      servedOptionKeys =
        if (query.isBlank() && style != null) setOf(style.first.key)
        else emptySet(),
      animationProven = query.isBlank(),
    )
  }

  internal suspend fun xHamsterPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        "3d" to "3d-animation",
        "mmd" to "mmd",
        "blender" to "blender",
        "game-parody" to "game-animation",
      )
    val style = selectedStyle(selected, slugs)
    val result =
      if (query.isBlank()) {
        client.fetchAnimationTag(
          SexVideoSource.XHAMSTER,
          style?.second ?: "animation",
          page,
        )
      } else {
        val anchored =
          listOf(query, style?.first?.label.orEmpty())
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
      servedOptionKeys =
        if (query.isBlank() && style != null) setOf(style.first.key)
        else emptySet(),
      animationProven = query.isBlank(),
    )
  }

  internal suspend fun epornerPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val slugs =
      mapOf(
        "3d" to "3d-animation",
        "mmd" to "mmd",
        "2d" to "2d",
        "sfm" to "sfm",
        "blender" to "blender",
      )
    val style = selectedStyle(selected, slugs)
    val category =
      selected.firstOrNull { !it.epornerCategorySlug.isNullOrBlank() }
    val served = mutableSetOf<String>()
    val result =
      when {
        query.isBlank() && category != null -> {
          served.add(category.key)
          client.fetchAnimationCategoryIntersection(
            category.epornerCategorySlug.orEmpty(),
            page,
          )
        }
        query.isBlank() && selected.isEmpty() ->
          client.fetchAnimationTag(SexVideoSource.EPORNER, "animation", page)
        query.isBlank() && style != null && selected.size == 1 -> {
          served.add(style.first.key)
          client.fetchAnimationTag(SexVideoSource.EPORNER, style.second, page)
        }
        else -> {
          // Compound "<terms>-animation" tag: inherently
          // animated candidates, selected options still proven
          // from detail tags.
          val terms =
            (listOf(query) + selected.map { it.label })
              .filter { it.isNotBlank() }.joinToString(" ")
          client.searchAnimation(SexVideoSource.EPORNER, terms, page)
        }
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
      servedOptionKeys = served,
      animationProven = true,
    )
  }

  /**
   * Work7 cross-section tube page. Category/tag-constrained
   * sources (Pornhub, RedTube, and the PornTrex category feed)
   * are animation-proven by the server filter itself; search-
   * anchored sources (XNXX, YouJizz, Tube8, and PornTrex
   * search) are not — every candidate still has to prove
   * animation from detail tags in [verifyCandidates], so real
   * film cannot leak in. Unproven candidates are capped at
   * 24 so proof detail fetches stay bounded (the merge takes
   * at most MAX_PER_SOURCE per source anyway). Selected
   * options are never claimed as served here; they prove
   * themselves from list/detail tags like the other tubes.
   */
  internal suspend fun tubeAnimationPage(
    source: SexVideoSource,
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
  ): SourcePage {
    val client = sexVideo ?: return SourcePage(emptyList(), 0, false, failed = true)
    val result =
      if (query.isBlank()) {
        client.fetchAnimationFeed(source, page)
      } else {
        val anchored =
          listOf(query, selected.firstOrNull()?.label.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")
        client.searchAnimation(source, anchored, page)
      }
    val raw =
      when (result) {
        is NetworkResult.Success -> result.data.map { it.toAnimationItem() }
        is NetworkResult.Error ->
          return SourcePage(emptyList(), 0, false, failed = true)
      }
    val proven =
      source == SexVideoSource.PORNHUB ||
        source == SexVideoSource.REDTUBE ||
        (source == SexVideoSource.PORNTREX && query.isBlank()) ||
        ((source == SexVideoSource.FREEPORNVIDEOS ||
          source == SexVideoSource.THUMBZILLA) && query.isBlank())
    val candidates = if (proven) raw else raw.take(24)
    return SourcePage(
      items = filterByQuery(candidates, query),
      rawCount = raw.size,
      hasMore = raw.isNotEmpty() && page < 200,
      animationProven = proven,
    )
  }

  private fun SexVideoItem.toAnimationItem(): AnimationItem =
    AnimationItem(
      source =
        when (source) {
          SexVideoSource.XVIDEOS -> StreamingSource.XVIDEOS
          SexVideoSource.XHAMSTER -> StreamingSource.XHAMSTER
          // 1.0.84: Eporner animation keeps the EPORNER identity;
          // the old if/else silently labelled it XVIDEOS.
          SexVideoSource.EPORNER -> StreamingSource.EPORNER
          // Work7: every cross-section tube keeps its own
          // identity — no fall-through to another source.
          SexVideoSource.PORNHUB -> StreamingSource.PORNHUB
          SexVideoSource.REDTUBE -> StreamingSource.REDTUBE
          SexVideoSource.PORNTREX -> StreamingSource.PORNTREX
          SexVideoSource.XNXX -> StreamingSource.XNXX
          SexVideoSource.YOUJIZZ -> StreamingSource.YOUJIZZ
          SexVideoSource.TUBE8 -> StreamingSource.TUBE8
          SexVideoSource.FREEPORNVIDEOS ->
            StreamingSource.FREEPORNVIDEOS
          SexVideoSource.THUMBZILLA -> StreamingSource.THUMBZILLA
          else -> StreamingSource.XVIDEOS
        },
      rawId = rawId,
      title = cleanTitle(title),
      pageUrl = pageUrl,
      posterUrl = thumbUrl,
      durationSeconds = durationSeconds,
      views = views,
      publishedAtUnix = publishedAtUnix,
      // Raw list tags: the blacklist check must see them
      // before any cleaning strips a blocked tag.
      tags = tags,
    )

  // Genre 3D of the current hentai sources

  private fun genre3dOnly(
    selected: List<AnimationVocabularyOption>,
  ): Boolean =
    selected
      .filter { it.group == AnimationVocabularyGroup.STYLE }
      .all { it.key == "3d" }

  internal suspend fun hentaigasmPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    // fix228: null = newest listing; slug = genre archive.
    genreSlug: String? = "3d",
  ): SourcePage {
    if (genreSlug == "3d" && !genre3dOnly(selected)) {
      return SourcePage(emptyList(), 0, false)
    }
    // Genre 3D is the intersection; selected options prove
    // themselves from detail tags, never from search relevance.
    val searchTerms = query.trim()
    val basePath = if (genreSlug == null) "$HENTAIGASM_BASE/"
      else "$HENTAIGASM_BASE/genre/$genreSlug/"
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> basePath
        searchTerms.isBlank() -> basePath + "page/$page/"
        page <= 1 -> basePath + "?s=" + encodeQuery(searchTerms)
        else -> basePath + "page/$page/?s=" + encodeQuery(searchTerms)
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
          .map { it.removePrefix("tag-").replace('-', ' ') } +
          listOfNotNull(genreSlug?.replace('-', ' '))
      // fix234: own-card date/views for the hentai newest
      // merge; the animation 3D path keeps null/0 exactly.
      val meta =
        if (genreSlug == "3d") null else adultCardMeta(card)
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.HENTAIGASM,
          views = meta?.views ?: 0L,
          publishedAtUnix = meta?.publishedAtUnix,
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = tags,
          episodeNumber = episode,
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 30 && page < 4,
      servedOptionKeys =
        if (selected.any { it.key == "3d" }) setOf("3d") else emptySet(),
    )
  }

  internal suspend fun watchHentaiPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    genreSlug: String? = "3d",
  ): SourcePage {
    if (genreSlug == "3d" && !genre3dOnly(selected)) {
      return SourcePage(emptyList(), 0, false)
    }
    // Genre 3D is the intersection; selected options prove
    // themselves from detail tags, never from search relevance.
    val searchTerms = query.trim()
    val basePath = if (genreSlug == null) "$WATCHHENTAI_BASE/"
      else "$WATCHHENTAI_BASE/genre/$genreSlug/"
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> basePath
        searchTerms.isBlank() -> basePath + "page/$page/"
        page <= 1 -> basePath + "?s=" + encodeQuery(searchTerms)
        else -> basePath + "page/$page/?s=" + encodeQuery(searchTerms)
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
      // fix234: own-card date/views for the hentai newest
      // merge; the animation 3D path keeps null/0 exactly.
      val meta =
        if (genreSlug == "3d") null else adultCardMeta(link)
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.WATCHHENTAI,
          views = meta?.views ?: 0L,
          // fix237: one publishedAtUnix only (duplicate arg
          // broke the build); card meta first, then the
          // container card date, never guessed.
          publishedAtUnix =
            meta?.publishedAtUnix ?: cardPublishedAtUnix(container),
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = listOfNotNull(genreSlug?.replace('-', ' ')),
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 30 && page < 2,
      servedOptionKeys =
        if (selected.any { it.key == "3d" }) setOf("3d") else emptySet(),
    )
  }

  internal suspend fun hentaiMamaPage(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    genreSlug: String? = "3d",
  ): SourcePage {
    if (genreSlug == "3d" && !genre3dOnly(selected)) {
      return SourcePage(emptyList(), 0, false)
    }
    // Genre 3D is the intersection; selected options prove
    // themselves from detail tags, never from search relevance.
    val searchTerms = query.trim()
    val basePath = if (genreSlug == null) "$HENTAIMAMA_BASE/"
      else "$HENTAIMAMA_BASE/genre/$genreSlug/"
    val url =
      when {
        searchTerms.isBlank() && page <= 1 -> basePath
        searchTerms.isBlank() -> basePath + "page/$page/"
        page <= 1 -> basePath + "?s=" + encodeQuery(searchTerms)
        else -> basePath + "page/$page/?s=" + encodeQuery(searchTerms)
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
      // fix234: own-card date/views for the hentai newest
      // merge; the animation 3D path keeps null/0 exactly.
      val meta =
        if (genreSlug == "3d") null else adultCardMeta(link)
      byUrl.getOrPut(pageUrl) {
        AnimationItem(
          source = StreamingSource.HENTAIMAMA,
          views = meta?.views ?: 0L,
          publishedAtUnix = meta?.publishedAtUnix,
          rawId = pageUrl.trimEnd('/').substringAfterLast('/'),
          title = cleanTitle(title),
          pageUrl = pageUrl,
          posterUrl = poster?.takeIf { it.startsWith("http") },
          tags = listOfNotNull(genreSlug?.replace('-', ' ')),
        )
      }
    }
    val raw = byUrl.values.toList()
    return SourcePage(
      items = filterByQuery(raw, query),
      rawCount = raw.size,
      hasMore = raw.size >= 20 && page < 6,
      servedOptionKeys =
        if (selected.any { it.key == "3d" }) setOf("3d") else emptySet(),
    )
  }

  internal suspend fun hentaiWpItems(
    source: StreamingSource, genreSlug: String?, page: Int,
  ): List<AnimationItem> =
    try {
      val result =
        when (source) {
          StreamingSource.HENTAIGASM -> hentaigasmPage("", emptyList(), page, genreSlug)
          StreamingSource.WATCHHENTAI -> watchHentaiPage("", emptyList(), page, genreSlug)
          StreamingSource.HENTAIMAMA -> hentaiMamaPage("", emptyList(), page, genreSlug)
          else -> return emptyList()
        }
      result.items.filter {
        !AnimationBlacklist.isBlockedText(it.title) &&
          !AnimationBlacklist.isBlockedTags(it.tags) }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }

  // Details + playback. Detail tags are checked here every time;
  // a blacklisted item answers NotFound, never a playable link.
  // ------------------------------------------------------------------

  suspend fun fetchDetails(item: AnimationItem): NetworkResult<AnimationDetails> {
    return try {
      if (AnimationBlacklist.isBlockedText(item.title) ||
        AnimationBlacklist.isBlockedTags(item.tags)
      ) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val details =
        when (item.source) {
          StreamingSource.RULE34VIDEO -> kvsDetails(item, RULE34VIDEO_BASE)
          StreamingSource.RULEVID -> kvsDetails(item, RULEVID_BASE)
          StreamingSource.RULE34TUBE -> rule34TubeDetails(item)
          StreamingSource.PORN3DX -> porn3dxDetails(item)
          StreamingSource.XVIDEOS, StreamingSource.XHAMSTER,
          StreamingSource.EPORNER, StreamingSource.PORNHUB,
          StreamingSource.REDTUBE, StreamingSource.PORNTREX,
          StreamingSource.XNXX, StreamingSource.YOUJIZZ,
          StreamingSource.TUBE8, StreamingSource.FREEPORNVIDEOS,
          StreamingSource.THUMBZILLA -> {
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
          StreamingSource.EPORNER, StreamingSource.PORNHUB,
          StreamingSource.REDTUBE, StreamingSource.PORNTREX,
          StreamingSource.XNXX, StreamingSource.YOUJIZZ,
          StreamingSource.TUBE8, StreamingSource.FREEPORNVIDEOS,
          StreamingSource.THUMBZILLA -> {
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
        capped.forEach { AdultHosts.rememberStreamHost(it.url, item.source) }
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
          StreamingSource.XVIDEOS -> SexVideoSource.XVIDEOS
          StreamingSource.XHAMSTER -> SexVideoSource.XHAMSTER
          // 1.0.84: see toAnimationItem — Eporner must not fall
          // through to XVIDEOS.
          StreamingSource.EPORNER -> SexVideoSource.EPORNER
          // Work7: cross-section tubes map back to themselves.
          StreamingSource.PORNHUB -> SexVideoSource.PORNHUB
          StreamingSource.REDTUBE -> SexVideoSource.REDTUBE
          StreamingSource.PORNTREX -> SexVideoSource.PORNTREX
          StreamingSource.XNXX -> SexVideoSource.XNXX
          StreamingSource.YOUJIZZ -> SexVideoSource.YOUJIZZ
          StreamingSource.TUBE8 -> SexVideoSource.TUBE8
          // fix209: FPV/Thumbzilla keep their own identity;
          // the old fall-through silently mapped them to
          // XVideos (and fetchDetails/resolveStreams had no
          // branch at all, so their animation items could
          // never prove themselves or play).
          StreamingSource.FREEPORNVIDEOS ->
            SexVideoSource.FREEPORNVIDEOS
          StreamingSource.THUMBZILLA -> SexVideoSource.THUMBZILLA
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
    return AnimationDetails(fetchKvsPage(item, base, item.pageUrl).second)
  }

  private fun kvsFreshUrl(url: String): String {
    val separator = if ("?" in url) "&" else "?"
    return url + separator + "cb=" + System.currentTimeMillis()
  }

  /**
   * fix199: fetch a KVS video page and parse it, proving the page
   * really is this video (flashvars video_id vs the id in
   * pageUrl, checked in parseKvsDetails). A mismatch means a
   * wrong/cached page arrived (e.g. minted through another
   * worker exit): refetch ONCE with a cache-buster and parse
   * again; a second mismatch propagates as an error instead of
   * showing another video's title/tags/links.
   */
  private suspend fun fetchKvsPage(
    item: AnimationItem,
    base: String,
    url: String,
  ): Pair<String, AnimationItem> {
    val html = fetchHtmlRetry(url, "$base/")
    try {
      return html to parseKvsDetails(item, html, base)
    } catch (e: KvsVideoMismatchException) {
      val freshHtml = fetchHtmlRetry(kvsFreshUrl(item.pageUrl), "$base/")
      return freshHtml to parseKvsDetails(item, freshHtml, base)
    }
  }

  private fun parseKvsDetails(
    item: AnimationItem,
    html: String,
    base: String,
  ): AnimationItem {
    // fix199: identity proof. When the pageUrl (or a numeric
    // rawId) carries the video id and flashvars reports one too,
    // they must agree; otherwise this page is a different video
    // (wrong/cached page) and fetchKvsPage refetches once, then
    // errors. Sources whose URL is slug-only (rule34.tube) have
    // no numeric id to check and skip this, as before.
    val expectedId =
      Regex("/videos?/([0-9]+)(?:/|$)")
        .find(item.pageUrl)?.groupValues?.getOrNull(1)
        ?: item.rawId.trim().takeIf { raw ->
          raw.isNotEmpty() && raw.all { ch -> ch.isDigit() }
        }
    val pageId = flashvarsVideoId(html)
    if (expectedId != null && pageId != null && expectedId != pageId) {
      throw KvsVideoMismatchException()
    }
    val doc = Jsoup.parse(html, base)
    // fix199: tags come ONLY from this video's flashvars
    // (video_categories + video_tags), shared by every KVS
    // source (rule34video / rule34.tube / rulevid). The old
    // page-global a[href*=/categories/], a[href*=/tags/] sweep
    // also collected trending/related cards' tags (live
    // 2026-12-10: 32 unrelated tags on a video with 5 real
    // ones), which polluted details and could blacklist-block
    // or genre-prove an item on another video's tags. When
    // flashvars carries neither field, keep the card's own tags
    // rather than scraping the page.
    val tags = LinkedHashSet<String>()
    for (field in listOf("video_categories", "video_tags")) {
      flashvarsValue(html, field)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotBlank() }
        ?.let { tags.addAll(it) }
    }
    if (tags.isEmpty()) tags.addAll(item.tags)
    // 1.0.84: RAW detail tags checked BEFORE cleanTags strips
    // blocked ones; the old post-clean check could never fire.
    // Applies to rule34video/rulevid too — the intended
    // blacklist behavior, now real. Blocked answers NotFound
    // via mapFailure.
    if (AnimationBlacklist.isBlockedTags(tags.toList())) {
      throw AnimationBlockedException()
    }
    // fix199: the real page title replaces the card title
    // (flashvars video_title first, then h1.title_video).
    // Before, details kept the possibly weak/truncated card
    // title forever, and title strengthening could never
    // improve a KVS card. A blocked page title blocks the item
    // here too, so the links path is covered as well.
    val pageTitle =
      firstNonBlank(
        flashvarsValue(html, "video_title"),
        doc.selectFirst("h1.title_video")?.text(),
      )?.let { cleanTitle(it) }?.takeIf { it.isNotBlank() }
    if (pageTitle != null && AnimationBlacklist.isBlockedText(pageTitle)) {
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
      title = pageTitle ?: item.title,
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
    // fix199: fetch the page FRESH on every play (cache-buster,
    // same as rule34.tube): the v-acctoken in the stream URLs is
    // bound to the exit IP that fetched the page (live
    // 2026-12-10: only the quality minted through the current
    // worker answered 206, the rest 403; switching worker
    // invalidates earlier links). A cached page would hand out
    // tokens for a previous exit.
    val (html, details) =
      fetchKvsPage(item, base, kvsFreshUrl(item.pageUrl))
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
          matchedTitle = details.title,
          downloadUrl = url,
        ),
      )
    }
    // fix199: highest quality first (within the 720p cap applied
    // above and again in resolveStreams), so the first link is
    // always the best playable one.
    return links.sortedByDescending { qualityHeight(it.qualityLabel) ?: 0 }
  }

  private suspend fun rule34TubeDetails(
    item: AnimationItem,
  ): AnimationDetails {
    return AnimationDetails(
      fetchKvsPage(item, RULE34TUBE_BASE, item.pageUrl).second,
    )
  }

  /**
   * 1.0.84: rule34.tube playback (proven live through the worker
   * 2026-12-07). The video page is fetched FRESH from the same
   * worker exit on every play (cache-buster): the get_file token
   * is IP-bound and a cached page answers 410. The raw
   * flashvars URL is function/0/-prefixed with a scrambled hash
   * (raw = 404); after [decodeKvsGetFileUrl] it 302s to
   * cdn.rule34.tube and Ranges 206. Only 720p was seen live;
   * alt fields are read anyway and the 720p cap still applies.
   */
  private suspend fun rule34TubeLinks(item: AnimationItem): List<StreamLink> {
    // Raw detail-tag/title blacklist check inside
    // parseKvsDetails (throws when blocked); fix199 also proves
    // identity there and refetches once on a mismatch.
    val (html, details) =
      fetchKvsPage(item, RULE34TUBE_BASE, kvsFreshUrl(item.pageUrl))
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
          matchedTitle = details.title,
          downloadUrl = url,
        ),
      )
    }
    // fix199: highest quality first (within the 720p cap applied
    // above and again in resolveStreams), so the first link is
    // always the best playable one.
    return links.sortedByDescending { qualityHeight(it.qualityLabel) ?: 0 }
  }

  /**
   * KVS kt_player scrambles the first 32 chars of the get_file
   * hash with the page license_code (standard algorithm, proven
   * live on rule34.tube 2026-12-07). fix198: the token grew from
   * 40 to 42 hex chars (live 2026-12-10: raw scrambled URL 404s,
   * decoded 302s to the CDN) — accept 32+ and keep the suffix
   * after char 32 untouched. Anything unexpected returns the URL
   * unchanged rather than a guessed decode.
   */
  private fun decodeKvsGetFileUrl(url: String, licenseCode: String): String {
    val match =
      Regex("(get_file/[0-9]+/)([0-9a-fA-F]{32,})(/)").find(url)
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
    if (AnimationBlacklist.isBlockedTags(tags.toList() + item.tags)) {
      throw AnimationBlockedException()
    }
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
    if (AnimationBlacklist.isBlockedTags(tags.toList())) {
      throw AnimationBlockedException()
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
    if (AnimationBlacklist.isBlockedTags(tags.toList())) {
      throw AnimationBlockedException()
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
    if (AnimationBlacklist.isBlockedTags(tags.toList())) {
      throw AnimationBlockedException()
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

  /** fix199: flashvars video_id disagrees with the pageUrl id. */
  private class KvsVideoMismatchException : Exception()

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
   * KVS pages occasionally arrive truncated through the worker.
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

  /**
   * fix234: publish date from a WordPress-style card, only
   * when the card itself carries one: a data-timestamp
   * (seconds or millis), a time[datetime] ISO value, or
   * relative "x hours ago" text. Null when none is present.
   */
  private fun cardPublishedAtUnix(container: Element?): Long? {
    if (container == null) return null
    val stamp =
      container.attr("data-timestamp").trim().toLongOrNull()
        ?: container.selectFirst("[data-timestamp]")
          ?.attr("data-timestamp")?.trim()?.toLongOrNull()
    if (stamp != null && stamp > 0L) {
      return if (stamp > 10_000_000_000L) stamp / 1000L else stamp
    }
    val dateTime =
      container.selectFirst("time[datetime]")
        ?.attr("datetime")?.trim().orEmpty()
    if (dateTime.isNotBlank()) {
      parsePublishedAt(dateTime)?.let { return it }
    }
    return parseRelativeUnix(container.text())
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
    // fix199: an escaped quote inside the value (a title with an
    // apostrophe) must not truncate it, and the field name needs
    // a word boundary so e.g. video_url never matches the tail
    // of a longer field name.
    val single =
      Regex("(?<![A-Za-z0-9_])" + field + "\\s*:\\s*'((?:\\\\.|[^'\\\\])*)'")
        .find(html)?.groupValues?.getOrNull(1)
    if (!single.isNullOrBlank()) return unescapeFlashvars(single)
    val double =
      Regex("(?<![A-Za-z0-9_])" + field + "\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        .find(html)?.groupValues?.getOrNull(1)
    return double?.let { unescapeFlashvars(it) }?.takeIf { it.isNotBlank() }
  }

  private fun unescapeFlashvars(value: String): String =
    value.replace("\\/", "/").replace("\\'", "'").replace("\\\"", "\"").replace("\\\\", "\\")

  /** fix199: flashvars video_id, quoted or bare numeric. */
  private fun flashvarsVideoId(html: String): String? {
    flashvarsValue(html, "video_id")?.trim()
      ?.takeIf { raw -> raw.isNotEmpty() && raw.all { ch -> ch.isDigit() } }
      ?.let { return it }
    return Regex("(?<![A-Za-z0-9_])video_id\\s*:\\s*([0-9]+)")
      .find(html)?.groupValues?.getOrNull(1)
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
      is KvsVideoMismatchException -> NetworkFailure.ParsingError(e)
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

  internal companion object {
    // fix204: cross-section tubes whose channel/model listings
    // serve the animation channel filter (proof from detail
    // tags). XNXX/XVideos have no proven server listing.
    val ANIMATION_CHANNEL_SOURCES =
      setOf(
        SexVideoSource.XHAMSTER,
        SexVideoSource.EPORNER,
        SexVideoSource.PORNHUB,
        SexVideoSource.REDTUBE,
        SexVideoSource.PORNTREX,
        SexVideoSource.TUBE8,
        SexVideoSource.YOUJIZZ,
        SexVideoSource.XVIDEOS,
        SexVideoSource.FREEPORNVIDEOS,
        SexVideoSource.THUMBZILLA,
      )
    val ANIMATION_CHANNEL_SOURCE_NAMES =
      ANIMATION_CHANNEL_SOURCES.map { it.name }.toSet()
    const val RULE34VIDEO_BASE = "https://rule34video.com"
    const val PORN3DX_BASE = "https://porn3dx.com"
    const val RULEVID_BASE = "https://rulevid.com"
    const val RULE34TUBE_BASE = "https://rule34.tube"
    const val HENTAIGASM_BASE = "https://hentaigasm.com"
    const val WATCHHENTAI_BASE = "https://watchhentai.net"
    const val HENTAIMAMA_BASE = "https://hentaimama.io"
    const val SOURCE_TIMEOUT_MS = 20_000L
    const val MAX_MERGED_PAGE_ITEMS = 80
    const val MIN_MERGED_PAGE_ITEMS = 20
    const val MAX_PER_SOURCE = 12
    // fix234: proven-fresh sources for the newest row (live
    // check 2026-12-13) + its caps. Membership alone is not
    // enough: a card also needs a real parsed publish date.
    val FRESH_ANIMATION_SOURCES =
      setOf(
        StreamingSource.PORN3DX,
        StreamingSource.RULE34VIDEO,
        StreamingSource.WATCHHENTAI,
        StreamingSource.PORNTREX,
        StreamingSource.REDTUBE,
        StreamingSource.XVIDEOS,
      )
    const val MAX_NEWEST_ROW_ITEMS = 30
    const val MAX_NEWEST_AGE_SECONDS = 90L * 86_400L
    const val MAX_NEWEST_FUTURE_SECONDS = 86_400L
    const val MAX_PER_SERIES = 3
    const val MAX_AI_DEFAULT = 8
    const val MAX_VERIFY_CANDIDATES = 60
    const val VERIFY_CHUNK_SIZE = 12
    // 1.0.88: proven-per-source target (merge cap is 12, the
    // rest is dedupe/backfill slack) and the global bound on
    // simultaneous proof detail fetches across all sources.
    const val VERIFY_TARGET = 24
    const val VERIFY_CONCURRENCY = 12
    // 1.0.88: page cache + straggler cut. The soft deadline only
    // bites when at least 6 of 9 sources already delivered 40+
    // items; otherwise the page waits up to the old 20 s cap.
    const val PAGE_CACHE_TTL_MS = 5L * 60L * 1000L
    const val INCOMPLETE_PAGE_TTL_MS = 60L * 1000L
    const val MAX_CACHED_PAGES = 24
    const val PREFETCH_DELAY_MS = 1_500L
    const val SOFT_DEADLINE_MS = 9_000L
    const val MIN_SOURCES_SOFT_DEADLINE = 6
    const val MIN_ITEMS_SOFT_DEADLINE = 40
    const val DEADLINE_POLL_MS = 100L
    // Staged loading + title strengthening: no per-page
    // cap — every weak title is fetched — but at most this
    // many details pages at once across all pages, so the
    // worker is never flooded. The session cache holds whole
    // pages of results (negative too), so a re-shown page
    // costs no new requests.
    const val FIRST_SNAPSHOT_MS = 2_500L
    const val TITLE_FETCH_CONCURRENCY = 4
    const val TITLE_FETCH_TIMEOUT_MS = 6_000L
    const val TITLE_FLUSH_MS = 400L
    const val MAX_CACHED_TITLES = 2000
    const val MIN_HTML_BYTES = 2_000
    const val MAX_ADULT_HEIGHT = 720
  }
}
