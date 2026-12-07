package com.example.data.remote.streaming

import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import java.io.File
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

/**
 * Contract for Iranian anime streaming source extractors (Filmjoo, Bolbol Jan,
 * animex).
 *
 * Sources are probed in parallel, fastest wins; a tie breaks by priority:
 * Filmjoo's open JSON API first, Bolbol Jan's search index second, animex's
 * open app API third.
 *
 * 1.0.2: Persian dub is gone — every provider returns Persian-subtitled links
 * only. The [audioType] parameter is kept on this interface so existing
 * callers keep compiling, but it is ignored: [StreamingFallbackResolver]
 * normalises it to [StreamAudioType.PERSIAN_SUB] before calling any provider,
 * and each client normalises it again internally. A link whose audio type is
 * evidenced as dub is dropped, never relabelled as sub.
 */
interface StreamingSourceProvider {
  val source: StreamingSource

  suspend fun fetchEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int? = null,
  ): NetworkResult<List<StreamLink>>
}

class BolbolJanSourceProvider(
  private val client: BolbolJanClient,
) : StreamingSourceProvider {
  override val source: StreamingSource = StreamingSource.BOLBOL_JAN

  override suspend fun fetchEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): NetworkResult<List<StreamLink>> =
    client.findEpisodeStreams(
      titleCandidates = titleCandidates,
      episodeNumber = episodeNumber,
      audioType = audioType,
      seasonNumber = seasonNumber,
    )
}

class FilmJooSourceProvider(
  private val client: FilmjooApiClient,
) : StreamingSourceProvider {
  override val source: StreamingSource = StreamingSource.FILMJOO

  override suspend fun fetchEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): NetworkResult<List<StreamLink>> {
    return when (
      val result =
        client.findEpisodeEntries(
          titleCandidates = titleCandidates,
          episodeNumber = episodeNumber,
          seasonNumber = seasonNumber,
        )
    ) {
      is NetworkResult.Success -> {
        val links =
          result.data.entries.toStreamLinks(
            source = source,
            matchedTitle = result.data.matchedTitle,
          )
        if (links.isEmpty()) {
          NetworkResult.Error(
            NetworkFailure.SourceUnavailable(
              "لینک قسمتی برای قسمت $episodeNumber پیدا نشد."
            )
          )
        } else {
          NetworkResult.Success(links)
        }
      }
      is NetworkResult.Error -> result
    }
  }
}

class AnimexSourceProvider(
  private val client: AnimexApiClient,
) : StreamingSourceProvider {
  override val source: StreamingSource = StreamingSource.ANIMEX

  override suspend fun fetchEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): NetworkResult<List<StreamLink>> {
    return when (
      val result =
        client.findEpisodeEntries(
          titleCandidates = titleCandidates,
          episodeNumber = episodeNumber,
          seasonNumber = seasonNumber,
        )
    ) {
      is NetworkResult.Success -> {
        val links =
          result.data.entries.toStreamLinks(
            source = source,
            matchedTitle = result.data.matchedTitle,
          )
        if (links.isEmpty()) {
          NetworkResult.Error(
            NetworkFailure.SourceUnavailable(
              "لینک قسمتی برای قسمت $episodeNumber پیدا نشد."
            )
          )
        } else {
          NetworkResult.Success(links)
        }
      }
      is NetworkResult.Error -> result
    }
  }
}

/**
 * 1.0.25: AniVault — English-sub only, LAST-resort normal fallback.
 * Delegates to [AniVaultApiClient.findEpisodeStreams]; the client's
 * injected OkHttp call timeout (60 s, set in [defaultProviders]) is
 * the physical bound, and [probeTimeoutMs] gives the probe the same
 * 60 s. The links' subtitles are English (StreamLink.subtitleUrl),
 * never Persian — see AniVaultApiClient.
 */
class AniVaultSourceProvider(
  private val client: AniVaultApiClient,
) : StreamingSourceProvider {
  override val source: StreamingSource = StreamingSource.ANIVAULT

  override suspend fun fetchEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): NetworkResult<List<StreamLink>> =
    client.findEpisodeStreams(
      titleCandidates = titleCandidates,
      episodeNumber = episodeNumber,
    )
}

/**
 * Parallel race: probes Filmjoo, Bolbol Jan and animex concurrently and
 * returns the first source that yields at least one (subtitled) link for
 * the episode — the fastest source wins, and a simultaneous finish breaks
 * by priority (Filmjoo > Bolbol Jan > animex). The losers are cancelled
 * once a winner is known.
 *
 * 1.0.25 — TWO PHASES: phase 1 races exactly the three sources above,
 * unchanged. Only when ALL of phase 1 fails does phase 2 race AniVault
 * (English-sub, 60 s probe) on its own. AniVault therefore never slows
 * down or steals a resolve the primaries could have served, and a
 * phase-2 resolve still honours the same rules: per-source timeouts,
 * parent cancellation, failure text, [excludedSources] and
 * [ResolvedStreamsResult.attemptedSources] (which reports the full
 * enabled set across both phases, not just the phase that won).
 *
 * Each probe has its own timeout (Filmjoo 15s, Bolbol Jan 15s, animex
 * 20s): a slow source no longer stalls the whole resolve the way the old
 * sequential chain did. Two layers enforce it — [withTimeout] around the
 * probe (the streaming clients are cancellable since 1.0.4, so a timeout
 * cancels the in-flight call) and a per-source OkHttp call timeout set in
 * [defaultProviders] (a physical bound per single HTTP request).
 *
 * When every probe fails, the error carries each source's reason
 * separately (timeout / DNS / HTTP code / not found) so the UI can show a
 * specific message. Sources are never named in user-visible text: they
 * are "منبع پخش ۱/۲/۳" in priority order.
 *
 * 1.0.10 — settings wiring (fixes review finding #1: the playback-source
 * toggles previously persisted but changed nothing). Source ↔ settings
 * mapping, defined ONCE here:
 * - source 1 = [StreamingSource.FILMJOO] ↔ `playbackSource1Enabled`
 * - source 2 = [StreamingSource.BOLBOL_JAN] ↔ `playbackSource2Enabled`
 * - source 3 = [StreamingSource.ANIMEX] ↔ `playbackSource3Enabled`
 * - source 4 = [StreamingSource.ANIVAULT] ↔ `playbackSource4Enabled`
 *   (1.0.25; toggle numbering is the toggle order, NOT the priority —
 *   AniVault's priority is 6, and its failure-text label is "منبع پخش ۶".
 *   Priorities 4/5 are the adult sources, which have no toggles.)
 * [enabledSources] supplies the currently enabled set (MainShell passes a
 * lambda reading the settings repository); [probeProviders] probes only
 * those. The default (no lambda passed) enables all three sources, so
 * existing callers that construct the resolver directly keep the old
 * behaviour.
 */
class StreamingFallbackResolver(
  providers: List<StreamingSourceProvider> = defaultProviders(),
  private val enabledSources: suspend () -> Set<StreamingSource> =
    { StreamingSource.orderedByPriority.toSet() },
) {
  private val orderedProviders = providers.sortedBy { it.source.priority }

  /**
   * The enabled live sources, in priority order. Sources disabled in
   * settings are never probed (and never appear in the failure text
   * either — the per-source reason lines only cover attempted sources).
   */
  private suspend fun probeProviders(): List<StreamingSourceProvider> {
    val enabled = enabledSources()
    return orderedProviders.filter { it.source in enabled }
  }

  suspend fun resolveWithFallback(
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int? = null,
    /**
     * 1.0.10: sources to skip for this resolve even when enabled — the
     * player passes the source whose buffering watchdog already failed,
     * so the re-resolve falls through to the remaining sources instead
     * of retrying the dead one. [ResolvedStreamsResult.attemptedSources]
     * still lists all enabled sources, not the excluded ones.
     */
    excludedSources: Set<StreamingSource> = emptySet(),
    /**
     * 1.0.11: preferred audio language (BCP 47, e.g. "ja" / "en") for
     * this episode. Links whose [StreamLink.audioLanguage] matches it
     * are ordered first; links with an unknown language (null — today
     * that is every link, because no source states a language) keep
     * their relative order and are never dropped, so a language the
     * episode does not offer simply falls back to the available audio.
     * The real per-track choice happens in the player (ExoPlayer's
     * audio-track selection on the file's own tracks); this ordering
     * only matters once a client starts populating [StreamLink.audioLanguage].
     */
    preferredAudioLanguage: String? = null,
  ): NetworkResult<ResolvedStreamsResult> {
    // 1.0.2: dub removed — whatever the caller asked for, only Persian-sub
    // links are resolved (this also covers RAW, which used to accept any
    // audio type, and the deprecated PERSIAN_DUB value).
    val effectiveAudioType = StreamAudioType.PERSIAN_SUB
    val enabled = probeProviders()
    // 1.0.25: TWO PHASES — phase 1 is the three primaries (Filmjoo /
    // Bolbol Jan / animex), phase 2 is AniVault alone. A source disabled
    // in settings or excluded for this resolve never enters either phase.
    // When the primaries are all disabled but AniVault is enabled, phase
    // 1 is empty and phase 2 still runs; when both phases are empty the
    // resolve fails exactly as before.
    val primaryProbes =
      enabled.filter { it.source !in excludedSources && it.source != StreamingSource.ANIVAULT }
    val fallbackProbes =
      enabled.filter { it.source !in excludedSources && it.source == StreamingSource.ANIVAULT }
    if (primaryProbes.isEmpty() && fallbackProbes.isEmpty()) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable(
          "برای این قسمت لینک پخشی پیدا نشد."
        )
      )
    }

    // Phase 1: the primaries, exactly as before — first non-empty success
    // wins, losers are cancelled. A phase-1 winner ends the resolve here;
    // AniVault is never probed for it.
    val (phase1Winner, phase1Failures) =
      racePhase(
        probes = primaryProbes,
        titleCandidates = titleCandidates,
        episodeNumber = episodeNumber,
        audioType = effectiveAudioType,
        seasonNumber = seasonNumber,
      )
    val winner: ProbeOutcome.Success?
    val failures: List<ProbeOutcome.Failed>
    if (phase1Winner != null) {
      winner = phase1Winner
      failures = phase1Failures
    } else if (fallbackProbes.isNotEmpty()) {
      // Phase 2: only when every primary failed (or none was available).
      // Its 60 s probe is the long pole of the whole resolve — the
      // caller's resolve cap must allow it (DetailsViewModel's
      // RESOLVE_TIMEOUT_MS is 90 s in 1.0.25: 20 s worst-case phase 1 +
      // 60 s phase 2 + 10 s slack). The AniVault budget itself is never
      // shortened to fit an old cap — see the 1.0.25 coordinator notes.
      val (phase2Winner, phase2Failures) =
        racePhase(
          probes = fallbackProbes,
          titleCandidates = titleCandidates,
          episodeNumber = episodeNumber,
          audioType = effectiveAudioType,
          seasonNumber = seasonNumber,
        )
      winner = phase2Winner
      // The failure text covers BOTH phases (sorted by priority below),
      // so a phase-2 failure still shows why each primary failed too.
      failures = phase1Failures + phase2Failures
    } else {
      winner = null
      failures = phase1Failures
    }

    if (winner != null) {
      // 1.0.11: prefer links whose audio language matches the request;
      // unknown-language links keep their order and are never dropped
      // (graceful fallback when the episode offers no such language).
      // sortedBy is stable, so equal keys keep the winner's own order.
      val orderedLinks =
        if (preferredAudioLanguage.isNullOrBlank()) {
          winner.links
        } else {
          winner.links.sortedBy { link ->
            if (link.audioLanguage.isNullOrBlank()) 1
            else if (link.audioLanguage.equals(preferredAudioLanguage, ignoreCase = true)) 0
            else 2
          }
        }
      return NetworkResult.Success(
        ResolvedStreamsResult(
          links = orderedLinks,
          activeSource = winner.source,
          // All enabled sources count as attempted (both phases), not
          // just the ones up to the winner as in the old sequential
          // chain — and not just the non-excluded ones: the caller asked
          // for this resolve with exclusions, but the result still
          // reports the full enabled set.
          attemptedSources = enabled.map { it.source },
        ),
        fromCache = winner.fromCache,
      )
    }

    // Honest failure message: never name the sources and never claim the
    // user's internet is down. A failed DNS lookup for a source looks exactly
    // like "no internet" from inside the scraper, so a failure's message must
    // not leak into the user-facing text. Whether the device is really offline
    // is decided on the UI layer (DetailsScreen checks the actual
    // connectivity); here we only say that no playable link was found, and
    // add one short line per source with its own reason.
    return NetworkResult.Error(
      NetworkFailure.SourceUnavailable(
        buildString {
          append("برای این قسمت لینک پخشی پیدا نشد.")
          failures.sortedBy { it.source.priority }.forEach { failure ->
            append("\nمنبع پخش ${failure.source.priority}: ${failure.reason}")
          }
        }
      )
    )
  }

  /**
   * One phase of the resolve race: probes [probes] concurrently and
   * returns the first source that yields at least one (subtitled) link,
   * plus every failure collected before the winner (or all failures
   * when nobody won). An empty [probes] list is a trivially lost phase:
   * no winner, no failures, no work started.
   *
   * supervisorScope: one probe failing (or timing out) must not cancel
   * the others — every probe runs to its own success/failure/timeout.
   * Parent cancellation (the ViewModel's resolve cap / job cancel)
   * propagates out of [probeSource] and cancels the whole race.
   */
  private suspend fun racePhase(
    probes: List<StreamingSourceProvider>,
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): Pair<ProbeOutcome.Success?, List<ProbeOutcome.Failed>> {
    if (probes.isEmpty()) return null to emptyList()
    return supervisorScope {
      val pending =
        probes
          .map { provider ->
            async {
              probeSource(
                provider = provider,
                titleCandidates = titleCandidates,
                episodeNumber = episodeNumber,
                audioType = audioType,
                seasonNumber = seasonNumber,
              )
            }
          }
          .toMutableList()
      val collectedFailures = mutableListOf<ProbeOutcome.Failed>()
      var foundWinner: ProbeOutcome.Success? = null
      // First non-empty success wins. `select` waits at a suspension
      // point, so the ViewModel's resolve cap can still fire here even while
      // a probe thread is stuck in a blocking request — the old
      // sequential chain had no suspension point during a request, which
      // is what made the cap ineffective.
      while (pending.isNotEmpty() && foundWinner == null) {
        val done =
          select<Deferred<ProbeOutcome>> {
            pending.forEach { deferred -> deferred.onAwait { deferred } }
          }
        pending.remove(done)
        when (val outcome = done.await()) {
          is ProbeOutcome.Success -> foundWinner = outcome
          is ProbeOutcome.Failed -> collectedFailures.add(outcome)
        }
      }
      if (foundWinner != null) {
        // Stragglers are pointless now; cancel them. A probe stuck in a
        // blocking request keeps its IO thread until its OkHttp timeout
        // fires, but the result is discarded.
        pending.forEach { it.cancel() }
      }
      foundWinner to collectedFailures
    }
  }

  /**
   * One source's probe, bounded by its own timeout. Never throws except
   * for parent cancellation (the ViewModel's resolve cap / job cancel), which
   * must propagate — a probe failure is always reported as [ProbeOutcome.Failed].
   */
  private suspend fun probeSource(
    provider: StreamingSourceProvider,
    titleCandidates: List<String>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
  ): ProbeOutcome {
    val timeoutMs = probeTimeoutMs(provider.source)
    return try {
      when (
        val result =
          withTimeout(timeoutMs) {
            provider.fetchEpisodeStreams(
              titleCandidates = titleCandidates,
              episodeNumber = episodeNumber,
              audioType = audioType,
              seasonNumber = seasonNumber,
            )
          }
      ) {
        is NetworkResult.Success -> {
          if (result.data.isNotEmpty()) {
            ProbeOutcome.Success(
              links = result.data,
              source = provider.source,
              fromCache = result.fromCache,
            )
          } else {
            ProbeOutcome.Failed(provider.source, REASON_NOT_FOUND)
          }
        }
        is NetworkResult.Error ->
          ProbeOutcome.Failed(provider.source, failureReason(result.failure))
      }
    } catch (e: TimeoutCancellationException) {
      ProbeOutcome.Failed(provider.source, REASON_TIMEOUT)
    } catch (e: CancellationException) {
      // Parent cancellation (resolve cap, job cancel): rethrow, never report
      // it as this source failing.
      throw e
    } catch (_: Exception) {
      // A provider is not supposed to throw (clients wrap with
      // safeNetworkCall), but one rogue throw must not kill the race.
      ProbeOutcome.Failed(provider.source, REASON_UNKNOWN)
    }
  }

  /**
   * Maps a probe's failure to one short user-facing reason. The provider's
   * own detail string is deliberately NOT passed through: it can name a
   * source or leak internals (URLs, titles), and the UI must only ever see
   * the generic "منبع پخش ۱/۲/۳" labels.
   */
  private fun failureReason(failure: NetworkFailure): String =
    when (failure) {
      is NetworkFailure.Timeout -> REASON_TIMEOUT
      is NetworkFailure.NoInternet ->
        if (failure.cause is UnknownHostException) REASON_DNS
        else REASON_UNREACHABLE
      is NetworkFailure.InfoServerUnreachable -> REASON_UNREACHABLE
      is NetworkFailure.NotFound -> REASON_NOT_FOUND
      is NetworkFailure.HttpError -> "خطای سرور (کد ${failure.code})"
      is NetworkFailure.RateLimited -> REASON_RATE_LIMITED
      is NetworkFailure.ParsingError -> REASON_PARSING
      is NetworkFailure.SourceUnavailable -> REASON_NOT_FOUND
      // 1.0.28: every source was tried and none had this title — the
      // same "no link for this episode" reason as NotFound.
      is NetworkFailure.NotAvailableInAnySource -> REASON_NOT_FOUND
      is NetworkFailure.GraphQLError -> REASON_UNKNOWN
      is NetworkFailure.Unknown -> REASON_UNKNOWN
    }

  /** One source's probe outcome. */
  private sealed interface ProbeOutcome {
    data class Success(
      val links: List<StreamLink>,
      val source: StreamingSource,
      val fromCache: Boolean,
    ) : ProbeOutcome

    data class Failed(
      val source: StreamingSource,
      val reason: String,
    ) : ProbeOutcome
  }

  companion object {
    // 1.0.4: one probe timeout per source — the wall clock a single
    // source's probe may take. Enforced twice: by withTimeout around the
    // probe in resolveWithFallback (the clients are cancellable, so it
    // cancels the in-flight call), and physically per HTTP request by a
    // per-source OkHttp call timeout in defaultProviders.
    private const val FILMJOO_PROBE_TIMEOUT_MS = 15_000L
    private const val BOLBOL_JAN_PROBE_TIMEOUT_MS = 15_000L
    private const val ANIMEX_PROBE_TIMEOUT_MS = 20_000L
    // 1.0.25: AniVault's watch call is a live scraper — ~28 s cold in
    // the 2026-12-03 research, ~3 s warm. 60 s is its whole budget
    // (search + watch + playlist fetch) and must never be shortened to
    // fit a caller's resolve cap — the cap was raised instead (see
    // DetailsViewModel.RESOLVE_TIMEOUT_MS). The OkHttp call timeout in
    // [defaultProviders] is the same 60 s.
    private const val ANIVAULT_PROBE_TIMEOUT_MS = 60_000L
    // 1.0.20b: adult sources never reach this resolver — AdultResolver
    // resolves Hanime/WatchHentai on its own path — but the `when`
    // below must be exhaustive over StreamingSource, so they get the
    // longest normal timeout (20s, same as animex) as a defensive
    // fallback. It is never actually used for an adult probe.
    private const val ADULT_PROBE_TIMEOUT_MS = 20_000L

    // Short user-facing probe-failure reasons (generic source labels only —
    // never a source name). Kept as literals like the other resolver
    // messages; see the report for the strings.xml keys if they are moved
    // to resources later.
    private const val REASON_TIMEOUT = "زمان پاسخ به پایان رسید"
    private const val REASON_DNS = "نشانی منبع یافت نشد"
    private const val REASON_UNREACHABLE = "دسترسی به منبع ممکن نشد"
    private const val REASON_NOT_FOUND = "لینکی برای این قسمت پیدا نشد"
    private const val REASON_RATE_LIMITED = "محدودیت موقت درخواست‌ها"
    private const val REASON_PARSING = "پاسخ منبع خوانا نبود"
    private const val REASON_UNKNOWN = "خطای نامشخص"

    private fun probeTimeoutMs(source: StreamingSource): Long =
      when (source) {
        StreamingSource.FILMJOO -> FILMJOO_PROBE_TIMEOUT_MS
        StreamingSource.BOLBOL_JAN -> BOLBOL_JAN_PROBE_TIMEOUT_MS
        StreamingSource.ANIMEX -> ANIMEX_PROBE_TIMEOUT_MS
        StreamingSource.ANIVAULT -> ANIVAULT_PROBE_TIMEOUT_MS
        StreamingSource.HANIME -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.WATCHHENTAI -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.HENTAIMAMA -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.HSTREAM -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.OPPAISTREAM -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.HENTAIGASM -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.PORNHUB -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.REDTUBE -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.EPORNER -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.HQPORNER -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.XVIDEOS -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.XNXX -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.XHAMSTER -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.FREEPORNVIDEOS -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.HENTAIPLAY -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.PORNTREX -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.YOUJIZZ -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.TUBE8 -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.THUMBZILLA -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.TNAFLIX -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.RULE34VIDEO -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.PORN3DX -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.RULEVID -> ADULT_PROBE_TIMEOUT_MS
        StreamingSource.RULE34TUBE -> ADULT_PROBE_TIMEOUT_MS
      }

    fun defaultProviders(
      // Never use a bare OkHttpClient() here: its defaults (10s/10s, no call
      // timeout) can leave a search hanging. Explicit timeouts keep a slow or
      // dead source from stalling the whole fallback chain.
      okHttpClient: OkHttpClient =
        OkHttpClient.Builder()
          .connectTimeout(15, TimeUnit.SECONDS)
          .readTimeout(30, TimeUnit.SECONDS)
          .callTimeout(60, TimeUnit.SECONDS)
          .build(),
      // Directory for the Bolbol Jan search-index disk cache (28 MB, 7 days).
      // Null means memory-only: the index is re-downloaded every process.
      cacheDir: File? = null,
      /**
       * 1.0.10 (#6): a shared [BolbolJanClient] to use instead of creating
       * one here. MainShell passes the SAME instance it gives to
       * `AnimeRepositoryImpl`, so the 28 MB index is downloaded once and
       * only one instance ever writes the disk cache file (see
       * [BolbolJanClient] — the write is atomic too). When null (the
       * default, e.g. direct resolver construction in PlayerActivity), a
       * single client is created here exactly as before.
       */
      bolbolJanClient: BolbolJanClient? = null,
    ): List<StreamingSourceProvider> {
      return listOf(
        // 1.0.4: each live source gets its own client with its probe timeout
        // as the OkHttp call timeout, so one hung HTTP request cannot stall
        // its probe past the timeout. newBuilder() keeps the shared
        // connection pool / dispatcher; only the call timeout changes.
        // NOTE: Bolbol Jan's probe is dominated by one 28 MB index download
        // on a cold cache — 15s is tight for it on a slow connection, and
        // the probe will fail there until the index is cached. That is the
        // specified timeout; the other sources can still win the race.
        FilmJooSourceProvider(
          FilmjooApiClient(okHttpClient.withCallTimeout(FILMJOO_PROBE_TIMEOUT_MS))
        ),
        BolbolJanSourceProvider(
          bolbolJanClient
            ?: BolbolJanClient(
              okHttpClient.withCallTimeout(BOLBOL_JAN_PROBE_TIMEOUT_MS),
              cacheDir,
            )
        ),
        AnimexSourceProvider(
          AnimexApiClient(okHttpClient.withCallTimeout(ANIMEX_PROBE_TIMEOUT_MS))
        ),
        // 1.0.25: AniVault, the phase-2 fallback — same 60 s call
        // timeout as its probe timeout. It is in the provider list so
        // the default (no lambda) enables it, but the two-phase race
        // only ever probes it after the three primaries all fail.
        AniVaultSourceProvider(
          AniVaultApiClient(okHttpClient.withCallTimeout(ANIVAULT_PROBE_TIMEOUT_MS))
        ),
      )
    }

    private fun OkHttpClient.withCallTimeout(timeoutMs: Long): OkHttpClient =
      newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
  }
}
