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

  // fix209: a finished growth run unmarks itself, so after
  // the grown tail expires (TTL) the next vocabulary fetch
  // regrows it instead of the tail being lost for the
  // whole process.
  @Synchronized
  fun unmark(key: String) {
    started.remove(key)
  }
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
    ChannelIndexGrowth.unmark("sex")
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
    ChannelIndexGrowth.unmark("animation")
  }
}

/**
 * Live suggestions for the sex-video channel filter. Every
 * source is failure-isolated and time-capped; a dead source
 * contributes nothing instead of failing the sheet.
 */
suspend fun SexVideoApiClient.suggestChannels(
  query: String,
  onPart: ((List<AdultChannelOption>) -> Unit)? = null,
): List<AdultChannelOption> {
  val slug = AdultChannels.slugify(query)
  if (slug.length < 2) return emptyList()
  // fix205: each source streams in as it lands; the slowest
  // source no longer holds every faster answer hostage.
  fun part(
    timeoutMs: Long = 12_000L,
    block: suspend () -> List<AdultChannelOption>,
  ): suspend () -> List<AdultChannelOption> = {
    val options = suggestPart(timeoutMs, block)
    if (options.isNotEmpty()) {
      onPart?.invoke(AdultChannels.clean(options))
    }
    options
  }
  val jobs =
    coroutineScope {
      listOf(
        // fix207: Pornhub profile pages are huge and often
        // truncated/lite; it gets a longer streaming budget
        // while every other source shows meanwhile.
        async {
          part(25_000L) { suggestPornhubChannels(query, slug) }()
        },
        async { part { suggestTube8Channels(slug) }() },
        async { part { suggestTnaFlixChannels(slug) }() },
        async { part { suggestRedTubeChannels(query) }() },
        async { part { suggestYouJizzChannels(query) }() },
        async { part { suggestPornTrexChannels(slug) }() },
        async { part { suggestEpornerChannels(slug) }() },
        async { part { suggestXHamsterChannels(slug) }() },
        async { part { suggestXVideosChannels(slug) }() },
        async {
          part { suggestFreePornVideosChannels(slug) }()
        },
        async { part { suggestThumbzillaChannels(slug) }() },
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
  onPart: ((List<AdultChannelOption>) -> Unit)? = null,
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
  fun part(
    timeoutMs: Long = 12_000L,
    block: suspend () -> List<AdultChannelOption>,
  ): suspend () -> List<AdultChannelOption> = {
    val options = suggestPart(timeoutMs, block)
    if (options.isNotEmpty()) {
      onPart?.invoke(AdultChannels.clean(options))
    }
    options
  }
  val jobs =
    coroutineScope {
      listOf(
        async {
          part {
            listOfNotNull(
              guessRule34Model(
                fetch, "https://rule34video.com",
                "RULE34VIDEO", "Rule34Video", slug,
              ),
            )
          }()
        },
        async {
          part {
            listOfNotNull(
              guessRule34Model(
                fetch, "https://rule34.tube",
                "RULE34TUBE", "Rule34Tube", slug,
              ),
            )
          }()
        },
        // fix204: every cross-section tube's live channel/model
        // suggestions join the animation filter, re-keyed as
        // animation options; their listings still prove
        // animation from detail tags, like Pornhub in fix203.
        async {
          part(25_000L) {
            sexVideo?.suggestPornhubChannels(query, slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestTube8Channels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestRedTubeChannels(query)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestYouJizzChannels(query)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestPornTrexChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestEpornerChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestXHamsterChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestXVideosChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestFreePornVideosChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
        async {
          part {
            sexVideo?.suggestThumbzillaChannels(slug)
              ?.asAnimation() ?: emptyList()
          }()
        },
      ).awaitAll()
    }
  return AdultChannels.clean(jobs.flatten())
}

private suspend fun suggestPart(
  timeoutMs: Long = 12_000L,
  block: suspend () -> List<AdultChannelOption>,
): List<AdultChannelOption> =
  try {
    // fix205: a suggestion source gets 12s, not the 20s
    // listing cap; streaming shows the rest meanwhile.
    // fix207: Pornhub passes 25s (see callers).
    withTimeoutOrNull(timeoutMs) { block() } ?: emptyList()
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
  for (candidate in slugCandidates(slug)) {
    val html =
      try {
        fetch("$base/models/$candidate/", "$base/")
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        continue
      }
    // A real model page links its own videos and carries
    // the name; a missing slug lands on a generic page
    // without the model path in its canonical/title.
    val doc = Jsoup.parse(html)
    val title = doc.title().lowercase()
    val canonical =
      doc.selectFirst("link[rel=canonical]")
        ?.attr("href").orEmpty()
    val nameTokens = slug.split('-').filter { it.isNotBlank() }
    val proven =
      "/models/$candidate" in canonical ||
        nameTokens.all { it in title }
    if (!proven) continue
    return AdultChannels.animationOption(
      sourceName = sourceName,
      kind = "model",
      slug = candidate,
      label = pageLabel(html, slug),
      sourceLabel = sourceLabel,
    )
  }
  return null
}

/**
 * Pornhub fetch with the bot-response retry the live probe
 * proved necessary: age-gate pages, 302-to-home and the lite
 * variant are retryable, a repeated 404 is a real negative.
 * Returns null when the page definitively is not there.
 */
internal suspend fun SexVideoApiClient.fetchPornhubText(
  url: String,
  attempts: Int = 3,
): String? {
  var notFound = 0
  repeat(attempts) {
    try {
      // fix207: keep truncated bodies — the partial page
      // already carries canonical/h1/viewkeys.
      val html = fetchTextTolerant(url)
      val gated =
        "js-ageDisclaimerModal" in html ||
          "ageDisclaimer" in html && "pcVideoListItem" !in html
      // The lite variant (bare "Pornhub" title, ~half size,
      // a handful of cards) is a bot response too.
      val lite = "<title>Pornhub</title>" in html
      // fix206: the age-disclaimer modal ships inside every
      // valid Pornhub page (live-probed 2026-12-10: the real
      // /model/ntr-anime page, 728 KB, canonical + h1 correct,
      // carries js-ageDisclaimerModal and zero pcVideoListItem
      // cards), so the marker alone must never reject a page
      // that proves itself. Proof first: a profile/search
      // canonical shape plus real video links or the profile
      // container. Only proof-less pages fall to gate/lite.
      val proof =
        ("/model/" in html || "/channels/" in html) &&
          ("viewkey=" in html ||
            "modelMostRecentVideosSection" in html ||
            "mostRecentVideosSection" in html ||
            "showAllChanelVideos" in html ||
            "videoSearchResult" in html)
      // fix207: the lite profile variant (bare "Pornhub"
      // title, zero viewkeys, live-probed on Pussy NTR4)
      // still proves itself by its canonical profile path
      // plus an h1 — existence and label are all a
      // suggestion needs. A missing model canonicalizes to
      // /pornstars, never to /model/<slug>.
      val liteProof =
        (canonicalSlug(html, "model") != null ||
          canonicalSlug(html, "channels") != null) &&
          "<h1" in html
      // fix207: a bounce to the home page (canonical root,
      // live-probed on both the model and the search URL)
      // is a bot response, never an answer: retry instead
      // of accepting it and finding no uploader.
      val homeBounce =
        Jsoup.parse(html)
          .selectFirst("link[rel=canonical]")
          ?.attr("href")?.trimEnd('/')
          .equals("https://www.pornhub.com")
      if (!homeBounce && html.length > 20_000 &&
        (proof || liteProof || (!gated && !lite))
      ) {
        return html
      }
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
    // fix207: exact slug first, alone with the uploader
    // search. The old shape fired seven parallel Pornhub
    // fetches (three slug forms x model/channel + search),
    // each retrying huge pages inside an 11s budget — the
    // hammering itself fed the lite/truncated responses
    // and the exact model (NTR Anime) starved. Alternate
    // forms only run when the exact wave found nothing.
    val exactModel = async {
      withTimeoutOrNull(22_000L) {
        guessPornhubProfile("model", slug, slug)
      }
    }
    val exactChannel = async {
      withTimeoutOrNull(22_000L) {
        guessPornhubProfile("channels", slug, slug)
      }
    }
    val uploaders = async {
      withTimeoutOrNull(22_000L) {
        pornhubSearchUploaders(query)
      } ?: emptyList()
    }
    val firstWave = AdultChannels.clean(
      listOfNotNull(exactModel.await(), exactChannel.await()) +
        uploaders.await(),
    )
    if (firstWave.isNotEmpty()) return@coroutineScope firstWave
    val alternates =
      slugCandidates(slug).filter { it != slug }
        .flatMap { candidate ->
          listOf(
            async {
              withTimeoutOrNull(11_000L) {
                guessPornhubProfile("model", slug, candidate)
              }
            },
            async {
              withTimeoutOrNull(11_000L) {
                guessPornhubProfile("channels", slug, candidate)
              }
            },
          )
        }
    AdultChannels.clean(alternates.awaitAll().filterNotNull())
  }
}

private suspend fun SexVideoApiClient.guessPornhubProfile(
  segment: String,
  slug: String,
  candidate: String,
): AdultChannelOption? {
  val html =
    fetchPornhubText(
      "https://www.pornhub.com/$segment/$candidate",
      // The exact typed slug is the likely profile and the
      // model page answers lite/gate most tries (live-probed
      // 1 full of 5); alternate forms stay cheap.
      attempts = if (candidate == slug) 6 else 2,
    ) ?: return null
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
  // A renamed profile redirects; the canonical carries the
  // final slug. A missing model lands on /pornstars, whose
  // canonical has no /model/ segment at all.
  val finalSlug = canonicalSlug(html, segment)
  if (finalSlug == null && container == null) return null
  return AdultChannels.sexOption(
    source = SexVideoSource.PORNHUB,
    kind = kind,
    slug = finalSlug ?: candidate,
    label = pageLabel(html, slug),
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
        encode(
          AdultChannels.transliterateFa(query)
            .trim().lowercase()
        ),
      attempts = 5,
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
    val words =
      AdultChannels.searchWords(label) +
        AdultChannels.searchWords(slug)
    // fix209: one transposed letter still keeps the real
    // uploader (the search page itself is the bound, so
    // this cannot flood the sheet).
    if (!tokens.all {
        AdultChannels.tokenMatchesFuzzy(it, words)
      }
    ) {
      continue
    }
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
      // fix207: partial bodies prove profiles too.
      val html = fetchTextTolerant(url)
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
): List<AdultChannelOption> = coroutineScope {
  val jobs =
    slugCandidates(slug).flatMap { candidate ->
      listOf("pornstar", "channel").map { segment ->
        async {
          val html =
            fetchAyloText(
              "https://www.tube8.com/$segment/$candidate/"
            ) ?: return@async null
          if (parseTube8Cards(html).isEmpty() &&
            !titleCarriesSlug(html, slug)
          ) {
            return@async null
          }
          AdultChannels.sexOption(
            SexVideoSource.TUBE8, segment,
            canonicalSlug(html, segment) ?: candidate,
            pageLabel(html, slug), "Tube8",
          )
        }
      }
    }
  AdultChannels.clean(jobs.awaitAll().filterNotNull())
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
      SexVideoSource.TNAFLIX, "channel",
      canonicalSlug(html, "channel") ?: slug,
      pageLabel(html, slug), "TNAFlix",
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
/** Hyphenated, underscored, dotted and joined slug forms. */
private fun slugCandidates(slug: String): List<String> =
  listOf(
    slug,
    slug.replace('-', '_'),
    // fix208: some models live under a dotted slug
    // ("first.last") that no hyphen form ever proves.
    slug.replace('-', '.'),
    slug.replace("-", ""),
  )
    .filter { it.length >= 2 }
    .distinct()

/** Final slug from a page canonical under [segment], if any. */
private fun canonicalSlug(html: String, segment: String): String? {
  val canonical =
    Jsoup.parse(html)
      .selectFirst("link[rel=canonical]")
      ?.attr("href").orEmpty()
  val slug =
    canonical.substringAfter("/$segment/", "")
      .substringBefore('/')
      .substringBefore('?')
      .substringBefore('#')
      .trim()
      .lowercase()
  return slug.takeIf {
    it.isNotBlank() &&
      it.all { c ->
        c.isLetterOrDigit() || c == '-' || c == '_' || c == '.'
      }
  }
}

/**
 * Real display name from the profile page itself (h1, else a
 * title head carrying the typed name), never the raw slug
 * candidate — a joined candidate label ("Ntranime") ranked
 * as an unrelated substring match and got buried.
 */
private fun pageLabel(html: String, slug: String): String {
  val doc = Jsoup.parse(html)
  val tokens = slug.split('-').filter { it.isNotBlank() }
  fun carries(text: String): Boolean {
    val words = AdultChannels.searchWords(text)
    // fix209: fuzzy, so a proven profile reached through a
    // transposed-letter slug shows its real h1 label, not
    // the prettified typo.
    return tokens.all {
      AdultChannels.tokenMatchesFuzzy(it, words)
    }
  }
  val heading =
    doc.selectFirst("h1")?.text()?.trim().orEmpty()
  if (heading.isNotBlank() && heading.length <= 80 &&
    carries(heading)
  ) {
    return AdultChannels.cleanLabel(heading)
  }
  val titleHead =
    AdultChannels.cleanLabel(
      doc.title().substringBefore(" - ")
        .substringBefore(" | ")
    )
  if (titleHead.length in 2..80 && carries(titleHead)) {
    return titleHead
  }
  return AdultChannels.prettifySlug(slug)
}

/**
 * Parallel slug-guess over one source's profile segments.
 * fix205: candidates fetch concurrently (they were serial,
 * up to six fetches deep), the title witness checks the
 * typed slug (a joined candidate can never appear in a
 * spaced title), a canonical profile path is an equal
 * witness, and the final slug/kind come from the canonical
 * so redirects page the real profile.
 */
private suspend fun SexVideoApiClient.guessProfiles(
  source: SexVideoSource,
  sourceLabel: String,
  slug: String,
  targets: List<Pair<String, String>>,
  extraCandidates: List<String> = emptyList(),
  url: (String, String) -> String,
  hasCards: (String) -> Boolean,
): List<AdultChannelOption> = coroutineScope {
  val candidates =
    (slugCandidates(slug) + extraCandidates).distinct()
  val jobs =
    candidates.flatMap { candidate ->
      targets.map { (segment, kind) ->
        async {
          // fix206: per-guess budget, like Pornhub above, so
          // one slow candidate cannot cancel a landed success
          // at the part cap.
          withTimeoutOrNull(11_000L) {
          val html =
            try {
              // fix207: partial bodies prove profiles too.
              fetchTextTolerant(url(segment, candidate))
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              return@withTimeoutOrNull null
            }
          val finalSlug = canonicalSlug(html, segment)
          val proven =
            hasCards(html) &&
              (titleCarriesSlug(html, slug) ||
                finalSlug == candidate)
          if (!proven) return@withTimeoutOrNull null
          val finalKind =
            targets.firstOrNull { (seg, _) ->
              canonicalSlug(html, seg) != null
            }?.second ?: kind
          AdultChannels.sexOption(
            source, finalKind, finalSlug ?: candidate,
            pageLabel(html, slug), sourceLabel,
          )
          }
        }
      }
    }
  AdultChannels.clean(jobs.awaitAll().filterNotNull())
}

internal suspend fun SexVideoApiClient.suggestPornTrexChannels(
  slug: String,
): List<AdultChannelOption> =
  guessProfiles(
    SexVideoSource.PORNTREX, "PornTrex", slug,
    listOf("channels" to "channel", "models" to "model"),
    url = { segment, candidate ->
      "https://www.porntrex.com/$segment/$candidate/"
    },
    hasCards = { parsePornTrexCards(it).isNotEmpty() },
  )

internal suspend fun SexVideoApiClient.suggestEpornerChannels(
  slug: String,
): List<AdultChannelOption> =
  // Trap (live-probed): a missing Eporner channel is a 200
  // generic page with zero cards and no canonical, and a
  // missing pornstar 404s with generic cards in the body —
  // status throws first, cards + title/canonical witness.
  guessProfiles(
    SexVideoSource.EPORNER, "Eporner", slug,
    listOf("channel" to "channel", "pornstar" to "pornstar"),
    extraCandidates = listOf("$slug-videos"),
    url = { segment, candidate ->
      "https://www.eporner.com/$segment/$candidate/"
    },
    hasCards = { parseEpornerAnimationCards(it).isNotEmpty() },
  )

internal suspend fun SexVideoApiClient.suggestXHamsterChannels(
  slug: String,
): List<AdultChannelOption> =
  guessProfiles(
    SexVideoSource.XHAMSTER, "xHamster", slug,
    listOf(
      "channels" to "channel",
      "pornstars" to "pornstar",
      "creators" to "creator",
    ),
    url = { segment, candidate ->
      "https://xhamster.com/$segment/$candidate"
    },
    hasCards = { parseXHamsterObjects(it).isNotEmpty() },
  )

/**
 * XVideos pornstar/model slug-guess (live-probed): the profile
 * pages carry the latest 8 server cards and no server paging;
 * channel/uploader/profile listings are JS-loaded (0 video
 * links) and are not faked.
 */
internal suspend fun SexVideoApiClient.suggestXVideosChannels(
  slug: String,
): List<AdultChannelOption> =
  guessProfiles(
    SexVideoSource.XVIDEOS, "XVideos", slug,
    listOf("pornstars" to "pornstar", "models" to "model"),
    url = { segment, candidate ->
      "https://www.xvideos.com/$segment/$candidate"
    },
    hasCards = {
      parseXVideosCards(it, SexVideoSource.XVIDEOS).isNotEmpty()
    },
  )

/** FPV network / Thumbzilla channel slug-guess (fix204). */
internal suspend fun SexVideoApiClient.suggestFreePornVideosChannels(
  slug: String,
): List<AdultChannelOption> =
  guessProfiles(
    SexVideoSource.FREEPORNVIDEOS, "FreePornVideos", slug,
    listOf("networks" to "network"),
    url = { segment, candidate ->
      "https://www.freepornvideos.xxx/$segment/$candidate/"
    },
    hasCards = { parseFreePornVideosCards(it).isNotEmpty() },
  )

internal suspend fun SexVideoApiClient.suggestThumbzillaChannels(
  slug: String,
): List<AdultChannelOption> =
  guessProfiles(
    SexVideoSource.THUMBZILLA, "Thumbzilla", slug,
    listOf("channel" to "channel"),
    url = { segment, candidate ->
      "https://www.thumbzilla.com/$segment/$candidate/"
    },
    hasCards = { parseThumbzillaCards(it).isNotEmpty() },
  )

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
    AdultChannels.transliterateFa(query).trim().lowercase()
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
      pageLabel(html, slug.replace('+', '-')), "RedTube",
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

/**
 * YouJizz alphabetical index, cached per letter.
 * fix209: same 6 h TTL as the channel vocabulary — the
 * letter page used to be cached for the whole process,
 * so renamed/removed models never refreshed.
 */
private object YouJizzLetterCache {
  private val byLetter =
    HashMap<Char, Pair<Long, List<AdultChannelOption>>>()

  @Synchronized
  fun get(letter: Char): List<AdultChannelOption>? {
    val entry = byLetter[letter] ?: return null
    if (System.currentTimeMillis() - entry.first >=
      AdultChannelVocabularyCache.TTL_MS
    ) {
      byLetter.remove(letter)
      return null
    }
    return entry.second
  }

  @Synchronized
  fun put(letter: Char, options: List<AdultChannelOption>) {
    if (options.isNotEmpty()) {
      byLetter[letter] = System.currentTimeMillis() to options
    }
  }
}

internal suspend fun SexVideoApiClient.suggestYouJizzChannels(
  query: String,
): List<AdultChannelOption> {
  // fix208: the first LATIN letter, not the first character
  // — "ntr" with a leading bracket, "123 ntr" still find the N index.
  // fix209: transliterate first, so a Persian keyboard
  // ("انیمه" -> "anime") reaches the A index too.
  val latinQuery = AdultChannels.transliterateFa(query)
  val letter =
    latinQuery.firstOrNull { it in 'a'..'z' || it in 'A'..'Z' }
      ?.uppercaseChar() ?: return emptyList()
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
  return AdultChannels.search(letterOptions, latinQuery)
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
        posterUrl = episode.thumbUrl,
      )
    out.add(fallbackEntryToAnime(registerFallbackEntry(entry)))
  }
  if (out.isNotEmpty()) saveFallbackRegistry()
  return out
}
