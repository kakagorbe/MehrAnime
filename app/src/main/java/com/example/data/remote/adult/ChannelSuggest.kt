package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamingSource
import com.example.domain.model.Anime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Live channel / model suggestions (fix203), the long-tail half
 * of the channel filter. The cached index vocabulary only ever
 * holds the popular head of each source (Pornhub's 36 channels,
 * Tube8's first pornstar page, ...), so typing a name in the
 * filter additionally asks the sources themselves:
 *  - Pornhub: slug-guess the model and the channel page (a
 *    missing model 301s to /pornstars, a missing channel 404s —
 *    both clean negatives) plus the uploader links of the
 *    video-search page, which finds models whose slug is not
 *    the typed name. Live-probed 2026-12-10: typing
 *    "Little Pony Wife" finds /model/little-pony-wife both ways.
 *  - Tube8 / TNAFlix / RedTube / rule34video / rule34.tube:
 *    slug-guess the profile listing and validate it really is
 *    that profile (cards, or the page title carrying the name).
 *  - RedTube: the Stars API list (23.5k names, one fetch) is
 *    part of the base vocabulary, searched locally.
 *  - YouJizz: the alphabetical index is fetched lazily per
 *    first letter and searched locally; the listing is the
 *    proven /search/<Name>-<page>.html shape.
 * Suggestions are NEVER written into the base vocabulary cache;
 * the caller merges cache matches (preferred) with live ones
 * and dedupes by key. The blacklist runs over every suggestion
 * before it can be shown, exactly like the cached vocabulary.
 *
 * The paginated indexes (Tube8 314 pages, TNAFlix 117,
 * rule34video 305, rule34.tube 74 — live-probed ends) also grow
 * in the background at low priority into the extended cache:
 * page 1 is already in the base vocabulary, the rest trickle
 * in one page at a time and stop at the site's own end
 * (404 / empty page), so coverage has no artificial cap and
 * the UI never waits on it.
 */

private object ChannelIndexGrowth {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val started = HashSet<String>()

  @Synchronized
  fun mark(key: String): Boolean = started.add(key)
}

/** Kick the sex-video index growth once per session. */
internal fun SexVideoApiClient.startSexChannelIndexGrowth() {
  if (!ChannelIndexGrowth.mark("sex")) return
  ChannelIndexGrowth.scope.launch {
    var tubePage = 2
    var tnaPage = 2
    var tubeDone = false
    var tnaDone = false
    var tubeFails = 0
    var tnaFails = 0
    // Sanity bound only; the real stop is each site's own end
    // (Tube8 page 315 = 404, TNAFlix page 118 = empty).
    while ((!tubeDone || !tnaDone) && tubePage < 1000 && tnaPage < 1000) {
      if (!tubeDone) {
        try {
          val options =
            parseChannelIndex(
              TUBE8_INDEX,
              fetchText(
                "https://www.tube8.com/pornstars/page/$tubePage/",
              ),
            )
          if (options.isEmpty()) {
            tubeDone = true
          } else {
            AdultChannelVocabularyCache.addExtended("sex", options)
            tubePage++
            tubeFails = 0
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: HttpStatusException) {
          if (e.code == 404) tubeDone = true
          else if (++tubeFails >= 5) tubeDone = true
        } catch (_: Exception) {
          if (++tubeFails >= 5) tubeDone = true
        }
        delay(1_200L)
      }
      if (!tnaDone) {
        try {
          val options =
            parseChannelIndex(
              TNAFLIX_INDEX,
              fetchText(
                "https://www.tnaflix.com/channels?page=$tnaPage",
              ),
            )
          if (options.isEmpty()) {
            tnaDone = true
          } else {
            AdultChannelVocabularyCache.addExtended("sex", options)
            tnaPage++
            tnaFails = 0
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: HttpStatusException) {
          if (e.code == 404) tnaDone = true
          else if (++tnaFails >= 5) tnaDone = true
        } catch (_: Exception) {
          if (++tnaFails >= 5) tnaDone = true
        }
        delay(1_200L)
      }
    }
  }
}

/** Kick the animation model-index growth once per session. */
internal fun startAnimationChannelIndexGrowth(
  fetch: suspend (String, String?) -> String,
  parse: (String, String, String) -> List<AdultChannelOption>,
) {
  if (!ChannelIndexGrowth.mark("animation")) return
  ChannelIndexGrowth.scope.launch {
    // (base, sourceName, sourceLabel); page 1 is already in the
    // base vocabulary. Ends live-probed: rule34video 305 pages
    // (306 = 404), rule34.tube 74 (75 = 404).
    val sources =
      listOf(
        Triple("https://rule34video.com", "RULE34VIDEO", "Rule34Video"),
        Triple("https://rule34.tube", "RULE34TUBE", "Rule34Tube"),
      )
    val pages = intArrayOf(2, 2)
    val done = booleanArrayOf(false, false)
    val fails = intArrayOf(0, 0)
    while ((!done[0] || !done[1]) && pages[0] < 1000 && pages[1] < 1000) {
      for (i in sources.indices) {
        if (done[i]) continue
        val (base, sourceName, sourceLabel) = sources[i]
        try {
          val options =
            parse(
              fetch("$base/models/${pages[i]}/", "$base/"),
              sourceName,
              sourceLabel,
            )
          if (options.isEmpty()) {
            done[i] = true
          } else {
            AdultChannelVocabularyCache.addExtended(
              "animation",
              options,
            )
            pages[i]++
            fails[i] = 0
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: HttpStatusException) {
          if (e.code == 404) done[i] = true
          else if (++fails[i] >= 5) done[i] = true
        } catch (_: Exception) {
          if (++fails[i] >= 5) done[i] = true
        }
        delay(1_200L)
      }
    }
  }
}

/**
 * Live suggestions for the sex-video channel filter. Every
 * source is failure-isolated and time-capped; a dead source
 * contributes nothing instead of failing the sheet.
 */
suspend fun SexVideoApiClient.suggestChannels(
  query: String,
): List<AdultChannelOption> {
  val slug = AdultChannels.slugify(query)
  if (slug.length < 2) return emptyList()
  val jobs =
    coroutineScope {
      listOf(
        async { suggestPart { suggestPornhubChannels(query, slug) } },
        async { suggestPart { suggestTube8Channels(slug) } },
        async { suggestPart { suggestTnaFlixChannels(slug) } },
        async { suggestPart { suggestRedTubeChannels(query) } },
        async { suggestPart { suggestYouJizzChannels(query) } },
        async { suggestPart { suggestPornTrexChannels(slug) } },
        async { suggestPart { suggestEpornerChannels(slug) } },
        async { suggestPart { suggestXHamsterChannels(slug) } },
        async { suggestPart { suggestXVideosChannels(slug) } },
        async { suggestPart { suggestFreePornVideosChannels(slug) } },
        async { suggestPart { suggestThumbzillaChannels(slug) } },
      ).awaitAll()
    }
  return AdultChannels.clean(jobs.flatten())
}

/**
 * Live suggestions for the animation channel filter: rule34
 * model slug-guesses plus every cross-section tube's
 * model/channel suggestions re-keyed as animation options
 * (their listings still prove animation from detail tags).
 */
internal suspend fun suggestAnimationChannels(
  query: String,
  sexVideo: SexVideoApiClient?,
  fetch: suspend (String, String?) -> String,
): List<AdultChannelOption> {
  val slug = AdultChannels.slugify(query)
  if (slug.length < 2) return emptyList()
  fun List<AdultChannelOption>.asAnimation() =
    map {
      AdultChannels.animationOption(
        sourceName = it.sexVideoSource!!.name,
        kind = it.kind,
        slug = it.slug,
        label = it.label,
        sourceLabel = it.sourceLabel,
      )
    }
  val jobs =
    coroutineScope {
      listOf(
        async {
          suggestPart {
            listOfNotNull(
              guessRule34Model(
                fetch, "https://rule34video.com",
                "RULE34VIDEO", "Rule34Video", slug,
              ),
              guessRule34Model(
                fetch, "https://rule34.tube",
                "RULE34TUBE", "Rule34Tube", slug,
              ),
            )
          }
        },
        // fix204: every cross-section tube's live channel/model
        // suggestions join the animation filter, re-keyed as
        // animation options; their listings still prove
        // animation from detail tags, like Pornhub in fix203.
        async {
          suggestPart {
            sexVideo?.suggestPornhubChannels(query, slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestTube8Channels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestRedTubeChannels(query)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestYouJizzChannels(query)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestPornTrexChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestEpornerChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestXHamsterChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestXVideosChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestFreePornVideosChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
        async {
          suggestPart {
            sexVideo?.suggestThumbzillaChannels(slug)
              ?.asAnimation() ?: emptyList()
          }
        },
      ).awaitAll()
    }
  return AdultChannels.clean(jobs.flatten())
}

private suspend fun suggestPart(
  block: suspend () -> List<AdultChannelOption>,
): List<AdultChannelOption> =
  try {
    withTimeoutOrNull(SexVideoApiClient.SOURCE_TIMEOUT_MS) { block() }
      ?: emptyList()
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    emptyList()
  }

private suspend fun guessRule34Model(
  fetch: suspend (String, String?) -> String,
  base: String,
  sourceName: String,
  sourceLabel: String,
  slug: String,
): AdultChannelOption? {
  val html =
    try {
      fetch("$base/models/$slug/", "$base/")
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      return null
    }
  // A real model page links its own videos and carries the
  // name; a missing slug lands on a generic page without the
  // model path in its canonical/title.
  val doc = Jsoup.parse(html)
  val title = doc.title().lowercase()
  val canonical =
    doc.selectFirst("link[rel=canonical]")?.attr("href").orEmpty()
  val nameTokens = slug.split('-').filter { it.isNotBlank() }
  val proven =
    "/models/$slug" in canonical ||
      nameTokens.all { it in title }
  if (!proven) return null
  return AdultChannels.animationOption(
    sourceName = sourceName,
    kind = "model",
    slug = slug,
    label = AdultChannels.prettifySlug(slug),
    sourceLabel = sourceLabel,
  )
}

/**
 * Pornhub fetch with the bot-response retry the live probe
 * proved necessary: age-gate pages, 302-to-home and the lite
 * variant are retryable, a repeated 404 is a real negative.
 * Returns null when the page definitively is not there.
 */
internal suspend fun SexVideoApiClient.fetchPornhubText(
  url: String,
): String? {
  var notFound = 0
  repeat(3) {
    try {
      val html = fetchText(url)
      val gated =
        "js-ageDisclaimerModal" in html ||
          "ageDisclaimer" in html && "pcVideoListItem" !in html
      // The lite variant (bare "Pornhub" title, ~half size,
      // a handful of cards) is a bot response too.
      val lite =
        html.length < 700_000 &&
          "<title>Pornhub</title>" in html
      if (!gated && !lite && html.length > 20_000) return html
    } catch (e: CancellationException) {
      throw e
    } catch (e: HttpStatusException) {
      if (e.code == 404 && ++notFound >= 2) return null
    } catch (_: Exception) {
      // Retryable transport failure.
    }
  }
  return null
}

internal suspend fun SexVideoApiClient.suggestPornhubChannels(
  query: String,
  slug: String,
): List<AdultChannelOption> {
  return coroutineScope {
    val model = async { guessPornhubProfile("model", slug) }
    val channel = async { guessPornhubProfile("channels", slug) }
    val uploaders = async { pornhubSearchUploaders(query) }
    AdultChannels.clean(
      listOfNotNull(model.await(), channel.await()) +
        uploaders.await(),
    )
  }
}

private suspend fun SexVideoApiClient.guessPornhubProfile(
  segment: String,
  slug: String,
): AdultChannelOption? {
  val html =
    fetchPornhubText("https://www.pornhub.com/$segment/$slug")
      ?: return null
  val doc = Jsoup.parse(html)
  val canonical =
    doc.selectFirst("link[rel=canonical]")?.attr("href").orEmpty()
  val kind = if (segment == "model") "model" else "channel"
  // A missing model 301s to /pornstars (canonical proves it);
  // a missing channel 404s (already null above). The profile
  // containers are the second witness.
  val container =
    if (kind == "model") {
      doc.selectFirst(
        "ul#modelMostRecentVideosSection, ul#mostRecentVideosSection",
      )
    } else {
      doc.selectFirst("ul#showAllChanelVideos")
    }
  if ("/$segment/$slug" !in canonical && container == null) {
    return null
  }
  val label =
    doc.selectFirst("h1[itemprop=name]")?.text()?.trim()
      ?.takeIf { it.isNotBlank() }
      ?: AdultChannels.cleanLabel(
        doc.title().substringBefore(" - "),
      ).takeIf { it.isNotBlank() && it.length > 1 }
      ?: AdultChannels.prettifySlug(slug)
  return AdultChannels.sexOption(
    source = SexVideoSource.PORNHUB,
    kind = kind,
    slug = slug,
    label = label,
    sourceLabel = "Pornhub",
  )
}

/**
 * Uploader links of the Pornhub video-search page: finds the
 * model/channel behind a typed name even when its slug is not
 * the name itself. Only uploaders matching every typed token
 * are kept, so unrelated search hits never enter the filter.
 */
private suspend fun SexVideoApiClient.pornhubSearchUploaders(
  query: String,
): List<AdultChannelOption> {
  val html =
    fetchPornhubText(
      "https://www.pornhub.com/video/search?search=" +
        encode(query.trim().lowercase()),
    ) ?: return emptyList()
  val tokens =
    AdultChannels.slugify(query).split('-').filter { it.isNotBlank() }
  if (tokens.isEmpty()) return emptyList()
  val doc = Jsoup.parse(html)
  val scope =
    doc.selectFirst("ul#videoSearchResult") ?: doc.body()
  val byKey = LinkedHashMap<String, AdultChannelOption>()
  for (link in scope.select("a[href]")) {
    val href = link.attr("href").trim()
    val (segment, kind) =
      when {
        href.startsWith("/model/") -> "/model/" to "model"
        href.startsWith("/channels/") -> "/channels/" to "channel"
        else -> continue
      }
    val slug =
      href.removePrefix(segment)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .trim()
        .lowercase()
    if (slug.isBlank() ||
      !slug.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    ) {
      continue
    }
    var label = AdultChannels.cleanLabel(link.text())
    if (label.isBlank() || label.length < 2) {
      label = AdultChannels.prettifySlug(slug)
    }
    val haystack =
      (label + " " + slug.replace('-', ' ')).lowercase()
    if (!tokens.all { it in haystack }) continue
    val option =
      AdultChannels.sexOption(
        source = SexVideoSource.PORNHUB,
        kind = kind,
        slug = slug,
        label = label,
        sourceLabel = "Pornhub",
      )
    byKey.getOrPut(option.key) { option }
  }
  return byKey.values.toList()
}

/** Aylo gate pages are small and cardless: retry, never trust. */
private suspend fun SexVideoApiClient.fetchAyloText(
  url: String,
): String? {
  repeat(3) {
    try {
      val html = fetchText(url)
      if (html.length > 30_000) return html
    } catch (e: CancellationException) {
      throw e
    } catch (e: HttpStatusException) {
      if (e.code == 404) return null
    } catch (_: Exception) {
      // Retryable transport failure.
    }
  }
  return null
}

private fun titleCarriesSlug(html: String, slug: String): Boolean {
  val title = Jsoup.parse(html).title().lowercase()
  val tokens =
    slug.split('-', '+', '_').filter { it.isNotBlank() }
  return tokens.isNotEmpty() && tokens.all { it in title }
}

internal suspend fun SexVideoApiClient.suggestTube8Channels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  val pornstar =
    fetchAyloText("https://www.tube8.com/pornstar/$slug/")
  if (pornstar != null &&
    (parseTube8Cards(pornstar).isNotEmpty() ||
      titleCarriesSlug(pornstar, slug))
  ) {
    out.add(
      AdultChannels.sexOption(
        SexVideoSource.TUBE8, "pornstar", slug,
        AdultChannels.prettifySlug(slug), "Tube8",
      ),
    )
  }
  val channel =
    fetchAyloText("https://www.tube8.com/channel/$slug/")
  if (channel != null &&
    (parseTube8Cards(channel).isNotEmpty() ||
      titleCarriesSlug(channel, slug))
  ) {
    out.add(
      AdultChannels.sexOption(
        SexVideoSource.TUBE8, "channel", slug,
        AdultChannels.prettifySlug(slug), "Tube8",
      ),
    )
  }
  return out
}

internal suspend fun SexVideoApiClient.suggestTnaFlixChannels(
  slug: String,
): List<AdultChannelOption> {
  val html =
    try {
      fetchText("https://www.tnaflix.com/channel/$slug")
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      return emptyList()
    }
  // Some real long-tail channels are empty; the title witness
  // keeps those findable, the background index covers the rest.
  if (parseTnaFlixCards(html).isEmpty() &&
    !titleCarriesSlug(html, slug)
  ) {
    return emptyList()
  }
  return listOf(
    AdultChannels.sexOption(
      SexVideoSource.TNAFLIX, "channel", slug,
      AdultChannels.prettifySlug(slug), "TNAFlix",
    ),
  )
}

/**
 * fix204 slug-guess suggestions for the index-only channel
 * sources (PornTrex / Eporner / xHamster): their channel
 * listings are proven (fetchChannelPage), so a typed name
 * that slugifies to a real channel is validated by the
 * listing itself — cards plus the page title carrying the
 * name. A missing slug (404, redirect to the index, or a
 * generic page without the name) yields nothing.
 */
/** Hyphenated + joined slug candidates ("21 Sextury"). */
private fun slugCandidates(slug: String): List<String> =
  listOf(slug, slug.replace("-", ""))
    .filter { it.length >= 2 }
    .distinct()

internal suspend fun SexVideoApiClient.suggestPornTrexChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  for (candidate in slugCandidates(slug)) {
    for ((segment, kind) in listOf(
      "channels" to "channel", "models" to "model",
    )) {
      val html =
        try {
          fetchText(
            "https://www.porntrex.com/$segment/$candidate/",
          )
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          continue
        }
      // Missing slug = clean 404 (fetchText throws); a real
      // page carries cards and the name in its title.
      if (parsePornTrexCards(html).isNotEmpty() &&
        titleCarriesSlug(html, candidate)
      ) {
        out.add(
          AdultChannels.sexOption(
            SexVideoSource.PORNTREX, kind, candidate,
            AdultChannels.prettifySlug(candidate), "PornTrex",
          ),
        )
      }
    }
  }
  return AdultChannels.clean(out)
}

internal suspend fun SexVideoApiClient.suggestEpornerChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  val channelCandidates =
    slugCandidates(slug) + listOf("$slug-videos")
  for (candidate in channelCandidates.distinct()) {
    val html =
      try {
        fetchText("https://www.eporner.com/channel/$candidate/")
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        continue
      }
    // Trap (live-probed): a missing Eporner channel is a 200
    // generic page with zero cards and no canonical — cards
    // plus the name in the title are the only witnesses.
    if (parseEpornerAnimationCards(html).isNotEmpty() &&
      titleCarriesSlug(html, candidate)
    ) {
      out.add(
        AdultChannels.sexOption(
          SexVideoSource.EPORNER, "channel", candidate,
          AdultChannels.prettifySlug(candidate), "Eporner",
        ),
      )
    }
  }
  for (candidate in slugCandidates(slug)) {
    val html =
      try {
        fetchText("https://www.eporner.com/pornstar/$candidate/")
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // Missing pornstar = 404 (its body carries generic
        // cards, so status is checked first via the throw).
        continue
      }
    // A real pornstar may redirect to a suffixed slug; the
    // canonical carries the final slug used for paging.
    val canonical =
      Jsoup.parse(html)
        .selectFirst("link[rel=canonical]")
        ?.attr("href").orEmpty()
    val finalSlug =
      canonical.substringAfter("/pornstar/", "")
        .substringBefore('/').trim().lowercase()
        .ifBlank { candidate }
    if (parseEpornerAnimationCards(html).isNotEmpty() &&
      titleCarriesSlug(html, candidate)
    ) {
      out.add(
        AdultChannels.sexOption(
          SexVideoSource.EPORNER, "pornstar", finalSlug,
          AdultChannels.prettifySlug(candidate), "Eporner",
        ),
      )
    }
  }
  return AdultChannels.clean(out)
}

internal suspend fun SexVideoApiClient.suggestXHamsterChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  for (candidate in slugCandidates(slug)) {
    for ((segment, kind) in listOf(
      "channels" to "channel",
      "pornstars" to "pornstar",
      "creators" to "creator",
    )) {
      val html =
        try {
          fetchText("https://xhamster.com/$segment/$candidate")
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          continue
        }
      // Missing slug = clean 404; creators may redirect to
      // pornstars, the canonical carries the final segment.
      val canonical =
        Jsoup.parse(html)
          .selectFirst("link[rel=canonical]")
          ?.attr("href").orEmpty()
      val finalKind =
        when {
          "/pornstars/" in canonical -> "pornstar"
          "/creators/" in canonical -> "creator"
          "/channels/" in canonical -> "channel"
          else -> kind
        }
      if (parseXHamsterObjects(html).isNotEmpty() &&
        titleCarriesSlug(html, candidate)
      ) {
        out.add(
          AdultChannels.sexOption(
            SexVideoSource.XHAMSTER, finalKind, candidate,
            AdultChannels.prettifySlug(candidate), "xHamster",
          ),
        )
      }
    }
  }
  return AdultChannels.clean(out)
}

/**
 * XVideos pornstar/model slug-guess (live-probed): the profile
 * pages carry the latest 8 server cards and no server paging;
 * channel/uploader/profile listings are JS-loaded (0 video
 * links) and are not faked.
 */
internal suspend fun SexVideoApiClient.suggestXVideosChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  for (candidate in slugCandidates(slug)) {
    for ((segment, kind) in listOf(
      "pornstars" to "pornstar", "models" to "model",
    )) {
      val html =
        try {
          fetchText("https://www.xvideos.com/$segment/$candidate")
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          continue
        }
      if (parseXVideosCards(html, SexVideoSource.XVIDEOS)
          .isNotEmpty() &&
        titleCarriesSlug(html, candidate)
      ) {
        out.add(
          AdultChannels.sexOption(
            SexVideoSource.XVIDEOS, kind, candidate,
            AdultChannels.prettifySlug(candidate), "XVideos",
          ),
        )
      }
    }
  }
  return AdultChannels.clean(out)
}


/** FPV network / Thumbzilla channel slug-guess (fix204). */
internal suspend fun SexVideoApiClient.suggestFreePornVideosChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  for (candidate in slugCandidates(slug)) {
    val html =
      try {
        fetchText(
          "https://www.freepornvideos.xxx/networks/$candidate/",
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        continue
      }
    if (parseFreePornVideosCards(html).isNotEmpty() &&
      titleCarriesSlug(html, candidate)
    ) {
      out.add(
        AdultChannels.sexOption(
          SexVideoSource.FREEPORNVIDEOS, "network", candidate,
          AdultChannels.prettifySlug(candidate), "FreePornVideos",
        ),
      )
    }
  }
  return AdultChannels.clean(out)
}

internal suspend fun SexVideoApiClient.suggestThumbzillaChannels(
  slug: String,
): List<AdultChannelOption> {
  val out = ArrayList<AdultChannelOption>()
  for (candidate in slugCandidates(slug)) {
    val html =
      try {
        fetchText("https://www.thumbzilla.com/channel/$candidate/")
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        continue
      }
    if (parseThumbzillaCards(html).isNotEmpty() &&
      titleCarriesSlug(html, candidate)
    ) {
      out.add(
        AdultChannels.sexOption(
          SexVideoSource.THUMBZILLA, "channel", candidate,
          AdultChannels.prettifySlug(candidate), "Thumbzilla",
        ),
      )
    }
  }
  return AdultChannels.clean(out)
}

/**
 * RedTube Stars API: the whole 23.5k-name vocabulary in one
 * fetch, part of the base channel vocabulary and searched
 * locally with no cap. The slug is the proven
 * /pornstar/<name+name> form.
 */
internal suspend fun SexVideoApiClient.fetchRedTubeStars():
  List<AdultChannelOption> {
  val body =
    fetchText(
      "https://api.redtube.com/?data=redtube.Stars.getStarList" +
        "&output=json",
    )
  val stars = JSONObject(body).optJSONArray("stars")
    ?: return emptyList()
  val bySlug = LinkedHashMap<String, AdultChannelOption>()
  for (i in 0 until stars.length()) {
    val name =
      stars.optJSONObject(i)?.optJSONObject("star")
        ?.optString("star_name")?.trim().orEmpty()
    if (name.isBlank()) continue
    val slug =
      name.lowercase()
        .replace(Regex("[^a-z0-9.]+"), "+")
        .trim('+')
    if (slug.isBlank()) continue
    bySlug.getOrPut(slug) {
      AdultChannels.sexOption(
        SexVideoSource.REDTUBE, "pornstar", slug, name, "RedTube",
      )
    }
  }
  return bySlug.values.toList()
}

internal suspend fun SexVideoApiClient.suggestRedTubeChannels(
  query: String,
): List<AdultChannelOption> {
  val slug =
    query.trim().lowercase()
      .replace(Regex("[^a-z0-9.]+"), "+")
      .trim('+')
  if (slug.length < 2) return emptyList()
  val html =
    fetchAyloText("https://www.redtube.com/pornstar/$slug")
      ?: return emptyList()
  if (parseRedTubeStarCards(html).isEmpty() &&
    !titleCarriesSlug(html, slug)
  ) {
    return emptyList()
  }
  return listOf(
    AdultChannels.sexOption(
      SexVideoSource.REDTUBE, "pornstar", slug,
      AdultChannels.prettifySlug(slug.replace('+', '-')),
      "RedTube",
    ),
  )
}

/**
 * RedTube pornstar listing cards (live-probed: ~22 a page,
 * data-video-id blocks linking /<id>). Title from the link
 * title / image alt / link text, whichever the card carries.
 */
internal fun SexVideoApiClient.parseRedTubeStarCards(
  html: String,
): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (block in doc.select("[data-video-id]")) {
    val rawId =
      block.attr("data-video-id").trim()
        .takeIf { it.isNotBlank() } ?: continue
    val link =
      block.selectFirst("a[href^=\"/\"]")
        ?: if (block.tagName() == "a") block else null
        ?: continue
    val href = link.attr("href").trim()
    if (!href.removePrefix("/").takeWhile { it.isDigit() }
        .equals(rawId) && rawId !in href
    ) {
      continue
    }
    val pageUrl =
      if (href.startsWith("http")) href
      else "https://www.redtube.com$href"
    val title =
      link.attr("title").trim().takeIf { it.isNotBlank() }
        ?: block.selectFirst("img[alt]")?.attr("alt")?.trim()
          ?.takeIf { it.isNotBlank() }
        ?: link.text().trim().takeIf { it.isNotBlank() }
        ?: continue
    val thumb =
      block.selectFirst("img[data-src]")?.attr("data-src")
        ?: block.selectFirst("img[src]")?.attr("src")
    val durationText =
      block.selectFirst(".duration, .time, [class*=duration]")
        ?.text().orEmpty()
    byUrl.getOrPut(pageUrl.substringBefore('?')) {
      SexVideoItem(
        source = SexVideoSource.REDTUBE,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl.substringBefore('?'),
        thumbUrl = thumb?.let { validThumbUrl(it) },
        durationSeconds = parseDuration(durationText),
        views = parseCompactCount(block.text()),
        ratingPercent = null,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

/** YouJizz alphabetical index, cached per letter for the session. */
private object YouJizzLetterCache {
  private val byLetter =
    HashMap<Char, List<AdultChannelOption>>()

  @Synchronized
  fun get(letter: Char): List<AdultChannelOption>? = byLetter[letter]

  @Synchronized
  fun put(letter: Char, options: List<AdultChannelOption>) {
    if (options.isNotEmpty()) byLetter[letter] = options
  }
}

internal suspend fun SexVideoApiClient.suggestYouJizzChannels(
  query: String,
): List<AdultChannelOption> {
  val letter =
    query.trim().firstOrNull()?.uppercaseChar()
      ?.takeIf { it in 'A'..'Z' } ?: return emptyList()
  val cached = YouJizzLetterCache.get(letter)
  val letterOptions =
    cached ?: run {
      val html =
        try {
          fetchText(
            "https://www.youjizz.com/pornstars/name/$letter",
          )
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          return emptyList()
        }
      val doc = Jsoup.parse(html)
      val bySlug = LinkedHashMap<String, AdultChannelOption>()
      for (link in doc.select("a[href]")) {
        val href = link.attr("href").trim()
        val match =
          Regex("^/search/([A-Za-z0-9-]+)-1[.]html$")
            .find(href) ?: continue
        val slug = match.groupValues[1]
        bySlug.getOrPut(slug.lowercase()) {
          AdultChannels.sexOption(
            SexVideoSource.YOUJIZZ, "pornstar", slug,
            slug.replace('-', ' '), "YouJizz",
          )
        }
      }
      val options = AdultChannels.clean(bySlug.values.toList())
      YouJizzLetterCache.put(letter, options)
      options
    }
  return AdultChannels.search(letterOptions, query)
}

/**
 * Oppai studio rows for the hentai channel filter (fix203):
 * a picked studio fetches its own /studio/<name> episode list
 * and registers the rows exactly like fallback-search rows, so
 * details/playback open through the existing Oppai chain.
 * Union with the Hanime brand rows; the name query still
 * applies to episode titles, a genre pick excludes studio
 * rows (they carry no proven genre data — never faked).
 */
internal suspend fun AdultResolver.oppaiStudioRows(
  studios: Set<String>,
  query: String,
  genres: Set<String>,
): List<Anime> {
  val client = oppaiStreamClient ?: return emptyList()
  if (studios.isEmpty() || genres.isNotEmpty()) return emptyList()
  val tokens =
    query.lowercase().split(' ').filter { it.length >= 2 }
  val episodes =
    coroutineScope {
      studios.map { studio ->
        async {
          try {
            withTimeoutOrNull(20_000L) {
              client.fetchStudioEpisodes(studio)
            } ?: emptyList()
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        }
      }.awaitAll().flatten()
    }
  val kept =
    episodes
      .distinctBy { it.url }
      .filter { episode ->
        tokens.isEmpty() ||
          tokens.all { it in episode.title.lowercase() }
      }
  val out = ArrayList<Anime>(kept.size)
  for (episode in kept) {
    val entry =
      HentaiFallbackEntry(
        domainId =
          SourceIds.hentaiFallbackDomainId(
            StreamingSource.OPPAISTREAM,
            episode.url,
          ),
        source = StreamingSource.OPPAISTREAM,
        displayTitle = episode.title,
        episodeNumber = episode.episodeNumber,
        pageUrl = episode.url,
        posterUrl = null,
      )
    out.add(fallbackEntryToAnime(registerFallbackEntry(entry)))
  }
  if (out.isNotEmpty()) saveFallbackRegistry()
  return out
}
