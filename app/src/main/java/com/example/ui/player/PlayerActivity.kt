package com.example.ui.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.example.LocaleHelper
import com.example.R
import com.example.data.local.SettingsDataStoreRepository
import com.example.data.local.db.MehrAnimeDatabase
import com.example.data.download.detectContainerOf
import com.example.data.download.extractPersianSidecar
import com.example.data.download.findSubtitleSidecar
import com.example.data.local.db.dao.DownloadDao
import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.isAdultSource
import com.example.data.remote.adult.AnimationApiClient
import com.example.data.remote.adult.CHROME_USER_AGENT
import com.example.data.remote.adult.HanimeApiClient
import com.example.data.remote.adult.HanimeWebSigner
import com.example.data.remote.adult.HStreamApiClient
import com.example.data.remote.adult.HentaiMamaApiClient
import com.example.data.remote.adult.HentaiPlayApiClient
import com.example.data.remote.adult.HentaigasmApiClient
import com.example.data.remote.adult.OppaiStreamApiClient
import com.example.data.remote.adult.SexVideoApiClient
import com.example.data.remote.adult.WatchHentaiApiClient
import com.example.data.remote.aniskip.AniSkipApiClient
import com.example.data.remote.aniskip.SkipInterval
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.jikan.JikanApiClient
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.BolbolJanClient
import com.example.data.remote.streaming.FilmjooApiClient
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingFallbackResolver
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.repository.AnimeRepositoryImpl
import com.example.data.repository.LibraryRepositoryImpl
import com.example.domain.model.AppAudioLanguage
import com.example.domain.model.AppLanguage
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.DefaultStreamQuality
import com.example.domain.model.DownloadStatus
import com.example.domain.model.UserSettings
import com.example.domain.repository.EpisodeProgress
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.MehrAnimeTheme
import com.example.ui.webview.WebViewPlayerActivity
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

  // The player keeps the locale the user picked in Settings, like
  // MainActivity: without this the player would fall back to the device
  // language. The activity declares configChanges in the manifest, so the
  // wrap only applies to a fresh creation — that is enough here.
  override fun attachBaseContext(newBase: Context) {
    super.attachBaseContext(LocaleHelper.wrap(newBase))
  }

  private lateinit var exoPlayer: ExoPlayer
  private lateinit var trackSelector: DefaultTrackSelector
  private lateinit var okHttpDataSourceFactory: OkHttpDataSource.Factory
  private lateinit var settingsRepository: SettingsDataStoreRepository
  private lateinit var subtitleStyleStore: PlayerSubtitleStyleStore
  private lateinit var libraryRepository: LibraryRepositoryImpl
  private lateinit var animeRepository: AnimeRepositoryImpl
  private lateinit var aniSkipApiClient: AniSkipApiClient
  private lateinit var jikanApiClient: JikanApiClient
  private lateinit var downloadDao: DownloadDao
  private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private var animeId: Int = 0
  private var animeTitle: String = ""
  private var coverImageUrl: String? = null
  private var episodeNumber: Int = 1
  // Season of the episode being played (1-based), from the intent when the
  // caller knows it; null when unknown (never assumed to be season 1).
  // Saved as 0 in episode-progress rows for "unknown season".
  private var seasonNumber: Int? = null
  private var episodeTitle by mutableStateOf("")
  // Dub is gone (1.0.2): the audio type is always Persian subtitle. The
  // field stays because the download id and the continue-watching record
  // are keyed by it; anything that arrives as PERSIAN_DUB is coerced to
  // PERSIAN_SUB in extractArgs().
  private var audioType by mutableStateOf(StreamAudioType.PERSIAN_SUB)
  private var sourceName by mutableStateOf("")
  // 1.0.55: the exact source the details screen resolved (see
  // EXTRA_SOURCE_ID) — every adult source shares the persianName
  // "بزرگسالان", so the name alone cannot say which source failed.
  private var sourceId: String = ""
  private var qualityOptions by mutableStateOf<List<PlayerQualityOption>>(emptyList())
  private var preferredQualityLabel: String = "720p"
  // 1.0.11: audio language. [preferredAudioLanguageState] is the
  // Settings choice (default Japanese — original audio); it is applied
  // to the track selector as a soft preference, so a file without that
  // track just plays its available audio. [audioTracksState] is the
  // file's own audio tracks (from onTracksChanged); [currentAudioTrackState]
  // is the one actually selected. A manual pick in the player overrides
  // the preference for this episode only ([manualAudioOverride]).
  private var preferredAudioLanguageState: AppAudioLanguage = AppAudioLanguage.JAPANESE
  private var audioTracksState by mutableStateOf<List<PlayerAudioTrack>>(emptyList())
  private var currentAudioTrackState by mutableStateOf<PlayerAudioTrack?>(null)
  private var manualAudioOverride: Boolean = false
  private var autoPlayNextEpisode: Boolean = true
  private var dataSaverEnabled: Boolean = false
  private var episodePlaylist: List<Pair<Int, String>> = emptyList()

  private var isPlayingState by mutableStateOf(false)
  private var isBufferingState by mutableStateOf(true)
  private var errorMessageState by mutableStateOf<String?>(null)
  private var currentPositionMsState by mutableLongStateOf(0L)
  private var durationMsState by mutableLongStateOf(0L)
  // Effective timeline end for the seek bar: the real duration when the
  // stream reports one, otherwise the furthest reachable point (buffered
  // end / furthest position seen). See refreshPositionFromPlayer().
  private var effectiveDurationMsState by mutableLongStateOf(0L)
  // Position a seek is travelling towards (-1 = no seek in flight), shown
  // by the seek bar instead of snapping back to the pre-seek position.
  private var seekTargetMsState by mutableLongStateOf(-1L)
  private var isSeekableState by mutableStateOf(false)
  private var playbackSpeedState by mutableFloatStateOf(1.0f)
  private var isFullscreenState by mutableStateOf(true)
  private var selectedQualityIndexState by mutableIntStateOf(0)
  private var subtitlesEnabledState by mutableStateOf(true)
  private var subtitleStyleState by mutableStateOf(PlayerSubtitleStyle())
  private var upNextState by mutableStateOf<PlayerUpNextState?>(null)
  private var isLockedState by mutableStateOf(false)

  // 1.0.5: opening/ending skip windows (AniSkip). Fetched once per
  // episode, cached in memory for the activity lifetime; the screen
  // shows a skip button while the position is inside a window, and
  // auto-skip (when enabled) seeks to the window end once per window.
  // No error is ever shown for this feature: a failed lookup just
  // means no button.
  private var skipTimesCache = mutableMapOf<Int, List<SkipInterval>>()
  private var currentSkipTimes by mutableStateOf<List<SkipInterval>>(emptyList())
  private var activeSkipWindow by mutableStateOf<SkipInterval?>(null)
  private var autoSkipOpeningsState by mutableStateOf(false)
  // Windows already auto-skipped, as "$episodeNumber|$startMs": after
  // the seek the position is past the window end, so this cannot loop;
  // if the user seeks back into the window, the button (not another
  // auto-seek) is their way out.
  private val autoSkippedWindows = mutableSetOf<String>()
  private var skipTimesJob: Job? = null
  // MAL id resolved once per anime (source details first, Jikan title
  // search as fallback); the anime never changes within this activity.
  private var resolvedMalId: Int? = null
  // 1.0.10 (U1): a failed MAL lookup is cached as "done, no id" too, so a
  // failed Jikan search is not re-run on every episode change.
  private var malIdLookupDone: Boolean = false
  private var skipTimesEpisode: Int = -1

  // Subtitle sync: cues decoded from the stream, kept with the player
  // position at which they were delivered, and the cues currently on
  // screen after applying the offset. Media3 1.5.1's Cue carries no
  // timing fields (startTimeUs/endTimeUs only exist from 1.6.0), so the
  // delivery position is the cue's start; each cue shows until the next
  // cue starts, capped at maxLineDurationMs (1.0.60 overlap fix — the old
  // behaviour showed every cue for a flat 5s, so two lines less than 5s
  // apart piled on top of each other). PlayerView's own subtitle view stays
  // off; our SubtitleView renders displayedCuesState (see PlayerScreen).
  // This is what makes the offset work for in-stream subtitles
  // (HLS-embedded / mkv-internal): Media3 has no public subtitle-delay
  // API, so the offset is applied here, on the decoded cues, instead of
  // in the decoder.
  private var subtitleOffsetMsState by mutableLongStateOf(0L)
  // 1.0.60: longest one cue stays on screen (overlap fix) — read by
  // refreshDisplayedCues alongside the offset, same pattern.
  private var maxLineDurationMsState by mutableLongStateOf(5_000L)
  private val subtitleCueBuffer = mutableListOf<BufferedCue>()
  private var displayedCuesState by mutableStateOf<List<Cue>>(emptyList())

  private var upNextCountdownJob: Job? = null
  private var resolveNextJob: Job? = null
  // M-P9: quality indices that already failed for this playback session, so the
  // auto-fallback on error never retries the same broken stream in a loop.
  private val failedQualityIndices = mutableSetOf<Int>()
  // fix258: bounded same-quality retries for transient network errors
  private var sameQualityRetryCount = 0
  private var sameQualityRetryIndex = -1
  private var sameQualityRetryAnchorMs = -1L
  // 1.0.10: source-level fallback (DESIGN.md Section 6) — the source whose
  // links are currently loaded (null for a local downloaded file, or when
  // the launch intent carried no source identity), the sources already
  // excluded for this episode, and the re-resolve job. See
  // startSourceLevelFallback().
  private var currentSource: StreamingSource? = null
  private val excludedSources = mutableSetOf<StreamingSource>()
  private var sourceFallbackJob: Job? = null
  // fix194: one fresh same-source re-resolve per episode attempt (a new
  // IP-bound media token on the current route) before the failed source
  // is excluded, plus a hard deadline for the whole re-resolve chain so
  // the loading spinner is always bounded. The generation counter makes
  // a re-resolve that finishes after its deadline (or after a manual
  // retry / episode change) a no-op instead of a surprise load.
  private var freshResolveTried = false
  private var sourceFallbackStartedAtMs = 0L
  private var sourceFallbackErrorRes = R.string.player_error_default
  private var sourceFallbackGeneration = 0
  // 1.0.4: buffer watchdog — start of the current continuous BUFFERING
  // episode (elapsedRealtime, monotonic) and the job that fires when it
  // lasts too long. Null / null means "not buffering right now".
  private var bufferingStartedAtMs: Long? = null
  private var bufferingWatchdogJob: Job? = null
  // fix258: progress-based watchdog — when the buffered position last
  private var bufferingLastProgressAtMs: Long? = null
  private var bufferingLastBufferedPositionMs: Long = -1L
  // M-P15: position/episode/quality restored from onSaveInstanceState (preferred
  // over the intent extras), plus whether the intent carried an explicit index.
  private var restoredPositionMs: Long? = null
  private var hasExplicitQualityIndex: Boolean = false
  private var pendingSeekMs: Long? = null
  private var seekTargetSetAtMs: Long = 0L
  private var maxSeenPositionMs: Long = 0L
  // fix258: last position the cue scheduler ran for; an unchanged
  private var lastCueRefreshPositionMs: Long = -1L

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    val appContext = applicationContext
    settingsRepository = SettingsDataStoreRepository(appContext)
    subtitleStyleStore = PlayerSubtitleStyleStore(appContext)
    val db = MehrAnimeDatabase.getInstance(appContext)
    downloadDao = db.downloadDao()
    libraryRepository =
      LibraryRepositoryImpl(
        watchlistDao = db.watchlistDao(),
        continueWatchingDao = db.continueWatchingDao(),
        titleMappingDao = db.titleMappingDao(),
        episodeProgressDao = db.episodeProgressDao(),
      )

    // 1.0.10: AniList is gone — the repository is built from the
    // streaming sources only, mirroring MainShell: one shared
    // BolbolJanClient for the repo and the resolver (#6), and the
    // playback-source toggles wired into the resolver (#1).
    val streamingOkHttpClient = NetworkModule.provideStreamingOkHttpClient()
    val streamingCacheDir = File(appContext.cacheDir, "streaming")
    val bolbolJanClient = BolbolJanClient(streamingOkHttpClient, streamingCacheDir)
    // 1.0.55: the adult clients — mirroring MainShell. WITHOUT them
    // the repository's adultResolver is null (it is built only when
    // all three adult clients are wired), so EVERY adult re-resolve
    // failed at once with SourceUnavailable: mid-play deaths and
    // quality switches for Hanime AND sex-video alike could never
    // recover, even though the fallback chain itself was fine. The
    // initial playback worked only because the details screen had
    // resolved the links beforehand (with MainShell's fully-wired
    // repository) and passed them in the intent.
    val hanimeApiClient = HanimeApiClient(streamingOkHttpClient, streamingCacheDir)
    val watchHentaiApiClient = WatchHentaiApiClient(streamingOkHttpClient)
    val hanimeSigner = HanimeWebSigner(appContext)
    val hentaiMamaApiClient = HentaiMamaApiClient(streamingOkHttpClient)
    val hStreamApiClient = HStreamApiClient(streamingOkHttpClient)
    // 1.0.56: Oppai.stream, last hentai fallback (same shared client).
    val oppaiStreamApiClient = OppaiStreamApiClient(streamingOkHttpClient)
    // 1.0.57: Hentaigasm, before Oppai in the chain (same shared client).
    val hentaigasmApiClient = HentaigasmApiClient(streamingOkHttpClient)
    // 1.0.58: HentaiPlay, after Hentaigasm and before Oppai in the
    // chain (same shared client).
    val hentaiPlayApiClient = HentaiPlayApiClient(streamingOkHttpClient)
    val sexVideoApiClient = SexVideoApiClient(streamingOkHttpClient)
    // 1.0.83: animation re-resolve must work mid-playback too.
    val animationApiClient =
      AnimationApiClient(
        okHttpClient = streamingOkHttpClient,
        sexVideo = sexVideoApiClient,
        hentaigasm = hentaigasmApiClient,
        watchHentai = watchHentaiApiClient,
        hentaiMama = hentaiMamaApiClient,
      )
    animeRepository =
      AnimeRepositoryImpl(
        titleMappingDao = db.titleMappingDao(),
        watchlistDao = db.watchlistDao(),
        continueWatchingDao = db.continueWatchingDao(),
        streamingFallbackResolver =
          StreamingFallbackResolver(
            StreamingFallbackResolver.defaultProviders(
              streamingOkHttpClient,
              streamingCacheDir,
              bolbolJanClient = bolbolJanClient,
            ),
            enabledSources = {
              val s = settingsRepository.settingsFlow.first()
              buildSet {
                if (s.playbackSource1Enabled) add(StreamingSource.FILMJOO)
                if (s.playbackSource2Enabled) add(StreamingSource.BOLBOL_JAN)
                if (s.playbackSource3Enabled) add(StreamingSource.ANIMEX)
                // fix228: source 4 (AniVault) was missing here, so
                // next-episode and mid-playback re-resolve never
                // reached the AniVault phase (MainShell had it).
                if (s.playbackSource4Enabled) add(StreamingSource.ANIVAULT)
              }
            },
          ),
        brokenLinkReportDao = db.brokenLinkReportDao(),
        filmjooApiClient = FilmjooApiClient(streamingOkHttpClient),
        animexApiClient = AnimexApiClient(streamingOkHttpClient),
        bolbolJanClient = bolbolJanClient,
        // 1.0.55: adult clients (see above) — without them the
        // player's adultResolver is null and no adult re-resolve
        // can ever run.
        hanimeApiClient = hanimeApiClient,
        watchHentaiApiClient = watchHentaiApiClient,
        hanimeSigner = hanimeSigner,
        hentaiMamaApiClient = hentaiMamaApiClient,
        hStreamApiClient = hStreamApiClient,
        oppaiStreamApiClient = oppaiStreamApiClient,
        hentaigasmApiClient = hentaigasmApiClient,
        hentaiPlayApiClient = hentaiPlayApiClient,
        sexVideoApiClient = sexVideoApiClient,
        animationApiClient = animationApiClient,
        streamingCacheDir = streamingCacheDir,
      )
    // 1.0.5: skip times run on the streaming client (no AniList
    // rate-limit interceptor) — the same client the resolve chain uses.
    aniSkipApiClient = AniSkipApiClient(streamingOkHttpClient)
    jikanApiClient = JikanApiClient(streamingOkHttpClient)

    extractArgs(intent, savedInstanceState)
    // 1.0.10: the source of the episode the intent launched with, so a
    // source-level fallback can exclude it (see sourceFromId /
    // sourceFromPersianName / sourceFromStreamUrl). The intent's
    // sourceName is internal only and is never shown in the UI.
    // 1.0.55: the exact source first — the persianName alone cannot
    // identify an adult source (all twelve share "بزرگسالان"), so
    // the old code always guessed HANIME here and the fallback
    // excluded HANIME instead of the source that actually failed
    // (e.g. a dead Pornhub re-resolve excluded nothing real and
    // re-tried Pornhub first).
    currentSource =
      sourceFromId(sourceId)
        ?: sourceFromPersianName(sourceName)
        ?: qualityOptions.firstOrNull()?.url?.let(::sourceFromStreamUrl)
    // 1.0.55: a local file has no streaming source — a downloaded
    // adult file's stored persianName ("بزرگسالان") must not turn
    // into HANIME here, or a broken local file would burn data on a
    // network re-resolve instead of showing the error card (the
    // loadEpisode path already sets null for local files; this
    // covers the downloads launch, which never goes through it).
    if (
      qualityOptions.firstOrNull()?.url?.let {
        it.startsWith("content://") || it.startsWith("file://")
      } == true
    ) {
      currentSource = null
    }
    applyFullscreenMode(enabled = true)

    // 1.0.10: the ExoPlayer media source runs on the streaming client
    // (no rate-limit interceptor) — the same client the resolve chain
    // uses. fix194: media bytes get a copy of that client with NO call
    // timeout. The shared 60 s call cap is right for resolve calls, but
    // a progressive MP4 is ONE call: a 123 MB file through the adult
    // worker cannot finish inside 60 s, so OkHttp killed healthy media
    // calls mid-load and the player spun through every quality.
    // newBuilder keeps the same worker interceptor, so
    // resolve and media take the identical route and IP-bound media
    // tokens stay valid; connect/read timeouts and the buffer watchdog
    // still bound a dead stream.
    val mediaOkHttpClient =
      streamingOkHttpClient.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()
    okHttpDataSourceFactory = OkHttpDataSource.Factory(mediaOkHttpClient)
    val dataSourceFactory = DefaultDataSource.Factory(this, okHttpDataSourceFactory)
    trackSelector =
      DefaultTrackSelector(this).apply {
        parameters =
          buildUponParameters()
            .apply {
              if (dataSaverEnabled) {
                setMaxVideoSize(854, 480)
              }
              setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabledState)
            }
            .build()
      }

    // fix258: explicit buffer policy instead of the Media3 1.5.1
    val loadControl =
      DefaultLoadControl.Builder()
        .setBufferDurationsMs(
          if (dataSaverEnabled) 30_000 else 60_000,
          if (dataSaverEnabled) 60_000 else 120_000,
          1_000,
          if (dataSaverEnabled) 2_000 else 3_000,
        )
        .setBackBuffer(30_000, true)
        .build()

    exoPlayer =
      ExoPlayer.Builder(this)
        .setTrackSelector(trackSelector)
        .setLoadControl(loadControl)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        // M-P6: take audio focus while playing and pause on unplug (becoming noisy).
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true)
        .build()

    exoPlayer.addListener(
      object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
          isPlayingState = isPlaying
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
          isBufferingState = playbackState == Player.STATE_BUFFERING
          if (playbackState == Player.STATE_BUFFERING) {
            // 1.0.4: a continuous BUFFERING episode starts the watchdog clock.
            noteBufferingStarted()
          } else {
            // Leaving BUFFERING (READY / ENDED / IDLE) ends the episode:
            // the clock resets, so short rebuffers never trip the watchdog.
            resetBufferingWatchdog()
          }
          if (playbackState == Player.STATE_READY) {
            errorMessageState = null
            durationMsState = exoPlayer.duration.coerceAtLeast(0L)
            applyPendingSeekIfAny()
            refreshPositionFromPlayer()
          } else if (playbackState == Player.STATE_ENDED) {
            persistContinueWatchingProgress()
            handleEpisodeEnded()
          }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
          refreshPositionFromPlayer()
        }

        // 1.0.11: the file's audio tracks arrive here — refresh the
        // audio picker state (and the current-track label) whenever the
        // track set changes (new episode, new quality, new source).
        override fun onTracksChanged(tracks: Tracks) {
          refreshAudioTracks()
        }

        override fun onPositionDiscontinuity(
          oldPosition: Player.PositionInfo,
          newPosition: Player.PositionInfo,
          reason: Int,
        ) {
          refreshPositionFromPlayer()
        }

        // Subtitle cues, decoded from the stream (HLS-embedded or
        // mkv-internal). They are buffered with the player position at
        // delivery; the poll loop re-times them by the sync offset.
        override fun onCues(cues: List<Cue>) {
          val nowMs = exoPlayer.currentPosition.coerceAtLeast(0L)
          var changed = false
          for (cue in cues) {
            val entry = BufferedCue(cue, nowMs)
            if (subtitleCueBuffer.none { cueKey(it) == cueKey(entry) }) {
              subtitleCueBuffer += entry
              changed = true
            }
          }
          if (changed) {
            refreshDisplayedCues(nowMs)
          }
        }

        override fun onPlayerError(error: PlaybackException) {
          // 1.0.10: a source-level re-resolve is already running — the old
          // stream erroring out is expected; stay on the buffering UI
          // until the new links arrive instead of showing the error card.
          if (sourceFallbackJob?.isActive == true) {
            isBufferingState = true
            return
          }
          // fix194: the terminal error card is already up (e.g. the
          // re-resolve deadline fired) — a late error from the old
          // stream must not restart the whole fallback chain behind it.
          // The retry button is the way back in.
          if (errorMessageState != null) return
          isBufferingState = false
          // 1.0.4: buffering ends here too — the watchdog clock stops; the
          // fallback load (if any) restarts it for the new quality.
          resetBufferingWatchdog()
          // M-P9: never surface the raw ExoPlayer message (it may embed the
          // stream URL). First try another quality that has not failed yet;
          // only once every quality has failed try another source, and
          // only then show the generic error card.
          // Same fallback path as the buffer watchdog (tryFallbackToNextQuality).
          // fix199: adult stream tokens are bound to the exit IP
          // that resolved them (KVS v-acctoken proven live
          // 2026-12-10: switching worker makes earlier links
          // answer 403). On an adult 403 every quality from this
          // resolve shares the stale binding, so cycling them
          // only delays recovery: go straight to the fix194
          // chain, whose first step is ONE fresh same-source
          // re-resolve minting links for the current exit (then
          // other sources). Non-adult or unknown sources keep
          // quality cycling — there a 403 can be one file only.
          if (isHttpForbidden(error) &&
            currentSource?.isAdultSource == true
          ) {
            failedQualityIndices += selectedQualityIndexState
            startSourceLevelFallback(R.string.player_error_default)
          } else if (trySameQualityRetry(error)) {
            // fix258: transient network failure — the same quality is
          } else if (!tryFallbackToNextQuality()) {
            startSourceLevelFallback(R.string.player_error_default)
          }
        }
      }
    )

    // C7: nothing starts playing until the real settings are known, so Data Saver
    // (480p cap + 480p quality pick) applies from the first seconds, not after
    // playback has already started on the wrong quality.
    lifecycleScope.launch {
      // 1.0.60: one-time subtitle migration (player-local store ->
      // shared store) before anything reads the style, so the style
      // below already includes migrated values.
      migrateSubtitleExtrasToSharedStore(settingsRepository, subtitleStyleStore)
      val initialSettings = settingsRepository.settingsFlow.first()
      dataSaverEnabled = initialSettings.dataSaverEnabled
      autoPlayNextEpisode = initialSettings.autoPlayNextEpisode
      // 1.0.5: auto-skip openings/endings, off by default.
      autoSkipOpeningsState = initialSettings.autoSkipOpenings
      preferredQualityLabel =
        if (initialSettings.dataSaverEnabled) "480p" else initialSettings.defaultQuality.label
      if (!hasExplicitQualityIndex) {
        selectedQualityIndexState =
          selectPreferredQualityIndex(
            options = qualityOptions,
            preferredLabel = preferredQualityLabel,
            dataSaver = dataSaverEnabled,
          )
      }
      // M-P14: restore the full subtitle style from the shared store
      // only (1.0.60: the player-local store was migrated above and is
      // never read again) — the same conversion the Settings popup
      // uses, so both UIs show the same values. Font size is already
      // clamped to 14..28sp in SettingsDataStore; unknown stored names
      // fall back safely.
      subtitleStyleState = initialSettings.toPlayerSubtitleStyle()
      subtitleOffsetMsState = initialSettings.subtitleOffsetMs
      maxLineDurationMsState = initialSettings.maxLineDurationMs
      // M-P5: restore the persisted playback speed.
      playbackSpeedState = initialSettings.playbackSpeed
      exoPlayer.setPlaybackSpeed(playbackSpeedState)
      // 1.0.11: the audio-language preference (default Japanese —
      // original audio) is applied as a soft ExoPlayer preference, so
      // a file whose tracks include it plays it, and a file without
      // it just plays its available audio. Persian subtitles are
      // preferred the same way when a file carries several text tracks.
      preferredAudioLanguageState = initialSettings.audioLanguage
      applyAudioLanguagePreference()
      applySubtitlesEnabled(initialSettings.enableSubtitlesByDefault)
      applyDataSaverTrackLimit()
      // M-P15: a restored instance-state position wins over the intent extra.
      val initialPositionMs =
        restoredPositionMs ?: intent.getLongExtra(EXTRA_INITIAL_POSITION_MS, 0L)
      loadQualityAtIndex(selectedQualityIndexState, startPositionMs = initialPositionMs)
      // 1.0.5: skip windows for the episode that just started loading.
      loadSkipTimesForEpisode()
    }

    lifecycleScope.launch {
      while (isActive) {
        if (::exoPlayer.isInitialized) {
          refreshPositionFromPlayer()
        }
        // fix258: 250 ms only while the position can actually move
        delay(if (isPlayingState || isBufferingState) 250L else 1_000L)
      }
    }

    lifecycleScope.launch {
      while (isActive) {
        delay(5_000L)
        if (isPlayingState) {
          persistContinueWatchingProgress()
          persistEpisodeProgress()
        }
      }
    }

    setContent {
      val settings by
        settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())

      MehrAnimeTheme(
        themeMode = settings.themeMode,
        fontStyle = settings.fontStyle,
        layoutDirection =
          if (settings.language == AppLanguage.ENGLISH) androidx.compose.ui.unit.LayoutDirection.Ltr
          else androidx.compose.ui.unit.LayoutDirection.Rtl,
        numberFormatMode = settings.numberFormatMode,
        language = settings.language,
      ) {
        PlayerScreen(
          player = exoPlayer,
          animeTitle = animeTitle,
          episodeTitle = episodeTitle,
          isPlaying = isPlayingState,
          isBuffering = isBufferingState,
          errorMessage = errorMessageState,
          currentPositionMs = currentPositionMsState,
          durationMs = durationMsState,
          effectiveDurationMs = effectiveDurationMsState,
          seekTargetMs = seekTargetMsState.takeIf { it >= 0L },
          canSeek = isSeekableState,
          displayedCues = displayedCuesState,
          playbackSpeed = playbackSpeedState,
          isFullscreen = isFullscreenState,
          subtitlesEnabled = subtitlesEnabledState,
          subtitleStyle = subtitleStyleState,
          qualityOptions = qualityOptions,
          selectedQualityIndex = selectedQualityIndexState,
          // 1.0.11: audio tracks for the AUDIO sheet + pill. The sheet
          // writes the choice back via onAudioTrackSelected (a manual
          // override for this episode); null clears it back to the
          // Settings preference.
          audioTracks = audioTracksState,
          currentAudioTrack = currentAudioTrackState,
          hasManualAudioOverride = manualAudioOverride,
          onAudioTrackSelected = { track -> selectAudioTrack(track) },
          hasPreviousEpisode = findPreviousEpisode() != null,
          hasNextEpisode = findNextEpisode() != null,
          isLocked = isLockedState,
          upNextState = upNextState,
          skipWindow = activeSkipWindow,
          autoSkipOpenings = autoSkipOpeningsState,
          onSkipWindow = { window -> performSeek(window.endMs) },
          onAutoSkipOpeningsChanged = { enabled ->
            autoSkipOpeningsState = enabled
            lifecycleScope.launch {
              settingsRepository.updateAutoSkipOpenings(enabled)
            }
          },
          onPlayWithExternalPlayer = {
            // 1.0.60: the selected quality may carry no separate
            // subtitle while another one does (per-quality subtitle
            // URLs) — fall back to the first one that has it.
            val externalSubtitleUrl =
              qualityOptions.getOrNull(selectedQualityIndexState)?.subtitleUrl
                ?.takeIf { it.isNotBlank() }
                ?: qualityOptions.firstOrNull { !it.subtitleUrl.isNullOrBlank() }?.subtitleUrl
            openWithExternalPlayer(externalSubtitleUrl)
          },
          onPlayNextNow = { playNextEpisode() },
          onCancelUpNext = { dismissUpNext() },
          onBackClick = {
            persistContinueWatchingProgress()
            finish()
          },
          onPlayPauseToggle = {
            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
          },
          onSeekTo = { position -> performSeek(position) },
          onSeekBy = { deltaMs -> performSeek(exoPlayer.currentPosition + deltaMs) },
          onSpeedSelected = { speed ->
            playbackSpeedState = speed
            exoPlayer.setPlaybackSpeed(speed)
            // M-P5: persist the speed so the next playback restores it.
            lifecycleScope.launch { settingsRepository.updatePlaybackSpeed(speed) }
          },
          onSubtitlesEnabledChanged = { enabled ->
            applySubtitlesEnabled(enabled)
            lifecycleScope.launch {
              settingsRepository.updateEnableSubtitlesByDefault(enabled)
            }
          },
          onSubtitleStyleChanged = { newStyle ->
            subtitleStyleState = newStyle
            subtitleOffsetMsState = newStyle.subtitleOffsetMs
            maxLineDurationMsState = newStyle.maxLineDurationMs
            // 1.0.60: persist all eight fields in the one shared store —
            // the Settings popup writes the same values through the
            // ViewModel, so the two UIs always agree.
            lifecycleScope.launch {
              settingsRepository.updateSubtitleFontSize(newStyle.fontSizeSp)
              settingsRepository.updateSubtitleTextColor(newStyle.textColor.name)
              settingsRepository.updateSubtitleBackground(newStyle.background.name)
              settingsRepository.updateSubtitleFontFamily(newStyle.fontFamily.name)
              settingsRepository.updateSubtitleBold(newStyle.bold)
              settingsRepository.updateSubtitleVerticalPosition(newStyle.verticalPosition.name)
              settingsRepository.updateSubtitleOffsetMs(newStyle.subtitleOffsetMs)
              settingsRepository.updateSubtitleMaxLineMs(newStyle.maxLineDurationMs)
            }
            refreshDisplayedCues(exoPlayer.currentPosition.coerceAtLeast(0L))
          },
          onQualitySelected = { index ->
            if (index != selectedQualityIndexState) {
              val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
              selectedQualityIndexState = index
              failedQualityIndices.clear()
              resetSameQualityRetries()
              freshResolveTried = false
              loadQualityAtIndex(index, startPositionMs = resumePos)
              // Persist the user's pick as the default quality, so the next
              // episode (and the next download) starts on it.
              val label = qualityOptions.getOrNull(index)?.qualityLabel.orEmpty()
              DefaultStreamQuality.entries
                .firstOrNull { label.contains(it.label, ignoreCase = true) }
                ?.let { quality ->
                  lifecycleScope.launch {
                    settingsRepository.updateDefaultQuality(quality)
                  }
                }
            }
          },
          onPlayPrevious = { playPreviousEpisode() },
          onPlayNext = { playNextEpisodeManually() },
          onToggleLock = { isLockedState = !isLockedState },
          onBrightnessChanged = { value -> applyBrightness(value) },
          onReportBrokenLink = { reportBrokenLink() },
          onToggleFullscreen = {
            val next = !isFullscreenState
            isFullscreenState = next
            applyFullscreenMode(next)
          },
          onRetry = {
            val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
            failedQualityIndices.clear()
            resetSameQualityRetries()
            // 1.0.10: a manual retry is a fresh attempt — sources excluded
            // by an earlier fallback chain are back in play, and any
            // re-resolve still running is abandoned.
            excludedSources.clear()
            freshResolveTried = false
            sourceFallbackGeneration++
            sourceFallbackJob?.cancel()
            loadQualityAtIndex(selectedQualityIndexState, startPositionMs = resumePos)
          },
        )
      }
    }
  }

  private fun extractArgs(intent: Intent, savedInstanceState: Bundle? = null) {
    animeId = intent.getIntExtra(EXTRA_ANIME_ID, 0)
    animeTitle = intent.getStringExtra(EXTRA_ANIME_TITLE).orEmpty()
    coverImageUrl = intent.getStringExtra(EXTRA_COVER_IMAGE_URL)
    episodeNumber = intent.getIntExtra(EXTRA_EPISODE_NUMBER, 1)
    seasonNumber = intent.getIntExtra(EXTRA_SEASON_NUMBER, -1).takeIf { it > 0 }
    episodeTitle =
      intent.getStringExtra(EXTRA_EPISODE_TITLE).orEmpty().ifBlank {
        getString(R.string.episode_fallback_title, toPersianNumber(episodeNumber))
      }
    audioType =
      intent.getStringExtra(EXTRA_AUDIO_TYPE)?.let { name ->
        runCatching { StreamAudioType.valueOf(name) }.getOrNull()
      } ?: StreamAudioType.PERSIAN_SUB
    // Dub no longer exists: anything arriving as dub plays as subtitle.
    if (audioType == StreamAudioType.PERSIAN_DUB) {
      audioType = StreamAudioType.PERSIAN_SUB
    }
    sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
    sourceId = intent.getStringExtra(EXTRA_SOURCE_ID).orEmpty()
    preferredQualityLabel = intent.getStringExtra(EXTRA_PREFERRED_QUALITY).orEmpty().ifBlank { "720p" }
    autoPlayNextEpisode = intent.getBooleanExtra(EXTRA_AUTO_PLAY_NEXT, true)
    subtitlesEnabledState = intent.getBooleanExtra(EXTRA_ENABLE_SUBTITLES, true)
    dataSaverEnabled = intent.getBooleanExtra(EXTRA_DATA_SAVER, false)

    val epNums = intent.getIntArrayExtra(EXTRA_EPISODE_NUMBERS) ?: intArrayOf()
    val epTitles = intent.getStringArrayListExtra(EXTRA_EPISODE_TITLES).orEmpty()
    episodePlaylist =
      epNums.mapIndexed { idx, num ->
        val rawTitle = epTitles.getOrNull(idx).orEmpty()
        num to
          rawTitle.ifBlank {
            getString(R.string.episode_fallback_title, toPersianNumber(num))
          }
      }

    val urls = intent.getStringArrayListExtra(EXTRA_QUALITY_URLS).orEmpty()
    val labels = intent.getStringArrayListExtra(EXTRA_QUALITY_LABELS).orEmpty()
    val referers = intent.getStringArrayListExtra(EXTRA_QUALITY_REFERERS).orEmpty()
    val userAgents = intent.getStringArrayListExtra(EXTRA_QUALITY_USER_AGENTS).orEmpty()
    // 1.0.10 (#10): subtitle URL per quality, carried by createIntent from
    // the PlayerQualityOption list (empty for callers that predate it).
    val subtitleUrls = intent.getStringArrayListExtra(EXTRA_QUALITY_SUBTITLE_URLS).orEmpty()

    qualityOptions =
      urls.mapIndexed { idx, url ->
        PlayerQualityOption(
          url = url,
          qualityLabel =
            labels.getOrNull(idx).orEmpty().ifBlank { getString(R.string.player_quality_unknown) },
          referer = referers.getOrNull(idx).orEmpty(),
          userAgent =
            userAgents.getOrNull(idx).orEmpty().ifBlank { JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT },
          subtitleUrl = subtitleUrls.getOrNull(idx)?.takeIf { it.isNotBlank() },
        )
      }

    val explicitIndex = intent.getIntExtra(EXTRA_SELECTED_QUALITY_INDEX, -1)
    hasExplicitQualityIndex = explicitIndex in qualityOptions.indices
    selectedQualityIndexState =
      if (hasExplicitQualityIndex) {
        explicitIndex
      } else {
        selectPreferredQualityIndex(
          options = qualityOptions,
          preferredLabel = preferredQualityLabel,
          dataSaver = dataSaverEnabled,
        )
      }

    // M-P15: a saved instance state (rotation / process recreation) wins over the
    // intent extras for episode, quality and start position.
    if (savedInstanceState != null) {
      episodeNumber = savedInstanceState.getInt(KEY_SAVED_EPISODE_NUMBER, episodeNumber)
      savedInstanceState.getString(KEY_SAVED_EPISODE_TITLE)?.takeIf { it.isNotBlank() }?.let {
        episodeTitle = it
      }
      val savedQualityIndex = savedInstanceState.getInt(KEY_SAVED_QUALITY_INDEX, -1)
      if (savedQualityIndex in qualityOptions.indices) {
        selectedQualityIndexState = savedQualityIndex
        hasExplicitQualityIndex = true
      }
      if (savedInstanceState.containsKey(KEY_SAVED_POSITION_MS)) {
        restoredPositionMs = savedInstanceState.getLong(KEY_SAVED_POSITION_MS, 0L)
      }
      isLockedState = savedInstanceState.getBoolean(KEY_SAVED_LOCKED, false)
    }
  }

  private fun selectPreferredQualityIndex(
    options: List<PlayerQualityOption>,
    preferredLabel: String,
    dataSaver: Boolean,
  ): Int {
    if (options.isEmpty()) return 0
    if (dataSaver) {
      val exact480 = options.indexOfFirst { it.qualityLabel.contains("480", ignoreCase = true) }
      if (exact480 >= 0) return exact480
      val lowestIdx =
        options.indices.minByOrNull { idx ->
          Regex("""(\d+)""").find(options[idx].qualityLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Int.MAX_VALUE
        }
      return lowestIdx ?: 0
    }
    val preferredMatch =
      options.indexOfFirst { it.qualityLabel.contains(preferredLabel, ignoreCase = true) }
    return if (preferredMatch >= 0) preferredMatch else 0
  }

  private fun findNextEpisode(): Pair<Int, String>? {
    if (episodePlaylist.isEmpty()) return null
    val currentIndex = episodePlaylist.indexOfFirst { it.first == episodeNumber }
    if (currentIndex >= 0 && currentIndex + 1 < episodePlaylist.size) {
      return episodePlaylist[currentIndex + 1]
    }
    return episodePlaylist.firstOrNull { it.first > episodeNumber }
  }

  private fun findPreviousEpisode(): Pair<Int, String>? {
    if (episodePlaylist.isEmpty()) return null
    val currentIndex = episodePlaylist.indexOfFirst { it.first == episodeNumber }
    if (currentIndex > 0) {
      return episodePlaylist[currentIndex - 1]
    }
    return episodePlaylist.lastOrNull { it.first < episodeNumber }
  }

  private fun handleEpisodeEnded() {
    val nextEp = findNextEpisode() ?: return
    if (upNextState != null) return

    upNextCountdownJob?.cancel()
    val initialCountdown = if (autoPlayNextEpisode) 5 else 0
    upNextState =
      PlayerUpNextState(
        nextEpisodeNumber = nextEp.first,
        nextEpisodeTitle = nextEp.second,
        coverImageUrl = coverImageUrl,
        countdownSeconds = initialCountdown,
        autoPlayEnabled = autoPlayNextEpisode,
      )

    if (autoPlayNextEpisode) {
      upNextCountdownJob =
        lifecycleScope.launch {
          var remaining = initialCountdown
          while (remaining > 0 && isActive) {
            delay(1_000L)
            remaining -= 1
            upNextState = upNextState?.copy(countdownSeconds = remaining)
          }
          if (isActive && upNextState != null) {
            playNextEpisode()
          }
        }
    }
    // When auto-play is off, playback simply stops here: the Up Next card
    // stays on screen so the user can start the next episode manually.
    // Nothing is resolved or preloaded in that case.
  }

  private fun dismissUpNext() {
    upNextCountdownJob?.cancel()
    resolveNextJob?.cancel()
    upNextState = null
  }

  /** Auto-play path: the Up Next card's countdown finished (or "play now"). */
  private fun playNextEpisode() {
    val target = upNextState ?: return
    if (target.isLoading) return

    upNextCountdownJob?.cancel()
    resolveNextJob?.cancel()
    upNextState = target.copy(isLoading = true, errorMessage = null)

    resolveNextJob =
      lifecycleScope.launch {
        val ok = resolveAndPlayEpisode(target.nextEpisodeNumber, target.nextEpisodeTitle)
        if (!ok) {
          upNextState =
            target.copy(
              isLoading = false,
              errorMessage = getString(R.string.player_up_next_error),
            )
        }
      }
  }

  /** Manual next/previous buttons: same resolve flow, failure is a toast. */
  private fun playAdjacentEpisode(targetNumber: Int, targetTitle: String) {
    if (targetNumber == episodeNumber) return
    resolveNextJob?.cancel()
    // 1.0.6: the previous episode's watchdog is still armed (set by
    // loadQualityAtIndex via restartBufferingWatchdog); without a reset
    // here it could fire mid-resolve of the NEW episode and run
    // tryFallbackToNextQuality for the OLD one, with a misleading toast.
    resetBufferingWatchdog()
    isBufferingState = true
    resolveNextJob =
      lifecycleScope.launch {
        val ok = resolveAndPlayEpisode(targetNumber, targetTitle)
        if (!ok) {
          isBufferingState = false
          Toast.makeText(
            this@PlayerActivity,
            getString(R.string.player_up_next_error),
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
  }

  private fun playPreviousEpisode() {
    val prev = findPreviousEpisode() ?: return
    dismissUpNext()
    playAdjacentEpisode(prev.first, prev.second)
  }

  private fun playNextEpisodeManually() {
    val next = findNextEpisode() ?: return
    dismissUpNext()
    playAdjacentEpisode(next.first, next.second)
  }

  /**
   * Resolves [number] (downloaded file first, then the network) and starts
   * playback from position 0. Returns false when the episode could not be
   * played at all (no details, no direct link and no embed link, or a
   * resolve error) — the caller decides how to surface that.
   */
  private suspend fun resolveAndPlayEpisode(number: Int, title: String): Boolean {
    // 1.0.10: a new episode starts with a clean source-exclusion set, and
    // any re-resolve of the previous episode is abandoned. The watchdog
    // is reset here too, so a slow resolve of the new episode cannot be
    // cut short by the previous episode's clock (#11, all entry paths:
    // manual prev/next as well as the auto-play Up Next path).
    sourceFallbackGeneration++
    sourceFallbackJob?.cancel()
    excludedSources.clear()
    freshResolveTried = false
    resetSameQualityRetries()
    resetBufferingWatchdog()
    // 1. Check offline downloaded file first
    val downloadId = "${animeId}_ep_${number}_${audioType.name}"
    val downloaded = downloadDao.getById(downloadId)
    val localFile = downloaded?.localFilePath?.let(::File)?.takeIf { it.exists() }
    if (downloaded?.status == DownloadStatus.COMPLETED.raw && localFile != null) {
      episodeNumber = number
      episodeTitle = title
      sourceName = downloaded.sourceName
      // 1.0.10: a local file has no streaming source to exclude — if it
      // fails, the quality fallback is the only level and the error card
      // follows (startSourceLevelFallback handles the null).
      currentSource = null
      qualityOptions =
        listOf(
          PlayerQualityOption(
            url = Uri.fromFile(localFile).toString(),
            qualityLabel = downloaded.qualityLabel,
            referer = "",
            userAgent = downloaded.userAgent,
            subtitleUrl = null,
          )
        )
      selectedQualityIndexState = 0
      upNextState = null
      failedQualityIndices.clear()
      // 1.0.2: a new episode starts clean — otherwise the previous
      // episode's max position and subtitle cues leak into this one
      // (wrong effective duration for HLS, stale cues at the same timestamps).
      maxSeenPositionMs = 0L
      subtitleCueBuffer.clear()
      displayedCuesState = emptyList()
      seekTargetMsState = -1L
      pendingSeekMs = null
      loadQualityAtIndex(0, startPositionMs = 0L)
      // 1.0.5: skip windows for the episode that just started.
      loadSkipTimesForEpisode()
      return true
    }

    // 2. Fetch anime details (memory/disk cached) and resolve streams
    val detailsResult = animeRepository.getAnimeDetails(animeId, forceRefresh = false)
    val anime = (detailsResult as? NetworkResult.Success)?.data ?: return false

    when (
      val streamResult =
        animeRepository.resolveEpisodeStreams(
          anime = anime,
          episodeNumber = number,
          audioType = audioType,
          // 1.0.10: the season was dropped here before — sources with
          // per-season catalogues (Bolbol Jan) filter on it.
          seasonNumber = seasonNumber,
          // 1.0.11: prefer streams whose audio matches the Settings
          // choice (soft — unknown-language links keep their order).
          preferredAudioLanguage = preferredAudioLanguageState.exoLanguage,
        )
    ) {
      is NetworkResult.Success -> {
        val directLinks = streamResult.data.links.filter { it.isDirectHlsOrVideo }
        if (directLinks.isNotEmpty()) {
          // 1.0.24: identity proof — never play a different title. A
          // mismatch means this source served the wrong title, so it
          // counts as failed: the source-level fallback re-resolves
          // without it, and the error card follows if no source is left.
          if (!servedTitleMatches(anime.displayTitle, directLinks)) {
            episodeNumber = number
            episodeTitle = title
            currentSource = streamResult.data.activeSource
            // fix194: a mismatched title must not get the fresh
            // same-source re-resolve — exclude it straight away.
            startSourceLevelFallback(
              R.string.player_error_default,
              allowFreshResolve = false,
            )
            return true
          }
          val options =
            directLinks.map { link ->
              PlayerQualityOption(
                url = link.url,
                qualityLabel = link.qualityLabel,
                referer = link.headers["Referer"].orEmpty(),
                userAgent =
                  link.headers["User-Agent"].orEmpty().ifBlank {
                    JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
                  },
                // 1.0.10 (#10): StreamLink.subtitleUrl, when the source
                // carries one (Filmjoo); Animex/Bolbol pass null.
                subtitleUrl = link.subtitleUrl,
              )
            }
          episodeNumber = number
          episodeTitle = title
          sourceName = streamResult.data.activeSource.persianName
          // 1.0.10: the source that served this episode, for the
          // source-level fallback (startSourceLevelFallback).
          currentSource = streamResult.data.activeSource
          qualityOptions = options
          selectedQualityIndexState =
            selectPreferredQualityIndex(
              options = options,
              preferredLabel = preferredQualityLabel,
              dataSaver = dataSaverEnabled,
            )
          upNextState = null
          failedQualityIndices.clear()
          // 1.0.2: a new episode starts clean — otherwise the previous
          // episode's max position and subtitle cues leak into this one
          // (wrong effective duration for HLS, stale cues at the same timestamps).
          maxSeenPositionMs = 0L
          subtitleCueBuffer.clear()
          displayedCuesState = emptyList()
          seekTargetMsState = -1L
          pendingSeekMs = null
          loadQualityAtIndex(selectedQualityIndexState, startPositionMs = 0L)
          // 1.0.5: skip windows for the episode that just started.
          loadSkipTimesForEpisode()
          return true
        } else {
          val embedLink = streamResult.data.links.firstOrNull()
          // 1.0.24: the same identity proof covers the embed path — a
          // mismatched embed link falls back instead of opening a
          // different title in the web player.
          if (embedLink != null && !servedTitleMatches(anime.displayTitle, listOf(embedLink))) {
            episodeNumber = number
            episodeTitle = title
            currentSource = streamResult.data.activeSource
            startSourceLevelFallback(
              R.string.player_error_default,
              allowFreshResolve = false,
            )
            return true
          }
          if (embedLink != null) {
            startActivity(
              WebViewPlayerActivity.createIntent(
                context = this@PlayerActivity,
                url = embedLink.url,
                title = "$animeTitle - $title",
                sourceName = streamResult.data.activeSource.persianName,
                referer = embedLink.headers["Referer"].orEmpty(),
              )
            )
            finish()
            return true
          }
          return false
        }
      }
      is NetworkResult.Error -> return false
    }
  }

  /**
   * Broken-link report for the episode that failed to play. The contract
   * lives on AnimeRepository (data agent): the implementation only inserts
   * a row into the local `broken_link_reports` table — there is no server
   * receiving reports yet and no admin view for them. The toast therefore
   * says the report was *recorded*, and never names the source.
   * The season comes from the intent when the caller passed it (the
   * details screen does); it stays null only when the caller did not know it.
   */
  private fun reportBrokenLink() {
    val streamUrl = qualityOptions.getOrNull(selectedQualityIndexState)?.url
    lifecycleScope.launch {
      val ok =
        runCatching {
          animeRepository.reportBrokenLink(
            animeId = animeId,
            animeTitle = animeTitle,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            sourceName = sourceName.ifBlank { null },
            streamUrl = streamUrl,
          )
        }.isSuccess
      Toast.makeText(
        this@PlayerActivity,
        if (ok) getString(R.string.player_report_broken_link_done)
        else getString(R.string.player_report_broken_link_failed),
        Toast.LENGTH_SHORT,
      ).show()
    }
  }

  // ---- Opening / ending skip (1.0.5, AniSkip + Jikan) -----------------
  // Fetched once per episode, in the background, while playback runs:
  // the player never waits for it and a failure just means no button.
  // The MAL id comes from the source details first (idMal when the source
  // carries one); only when it is null does the Jikan title search run.
  // A failed lookup — no idMal anywhere, no Jikan match, no network —
  // leaves currentSkipTimes empty and shows nothing.
  // 1.0.10 (DESIGN.md Section 6): the Jikan-resolved MAL id IS the id
  // passed to the AniSkip call (resolveMalId, below) — verified, no
  // wiring change needed. Source Anime rows carry idMal == null, so
  // skip windows stay unavailable unless that lookup resolved one;
  // no MAL id is ever invented.
  private fun loadSkipTimesForEpisode() {
    val episode = episodeNumber
    skipTimesJob?.cancel()
    if (episode != skipTimesEpisode) {
      skipTimesEpisode = episode
      autoSkippedWindows.clear()
    }
    skipTimesCache[episode]?.let {
      currentSkipTimes = it
      activeSkipWindow = null
      return
    }
    currentSkipTimes = emptyList()
    activeSkipWindow = null
    skipTimesJob =
      lifecycleScope.launch {
        val intervals =
          runCatching {
            val malId = resolveMalId() ?: return@launch
            aniSkipApiClient.getSkipTimes(malId, episode)
          }.getOrDefault(emptyList())
        // The episode may have changed while the lookup ran; never
        // apply another episode's windows to this one.
        if (episode != episodeNumber) return@launch
        skipTimesCache[episode] = intervals
        currentSkipTimes = intervals
      }
  }

  private suspend fun resolveMalId(): Int? {
    resolvedMalId?.let { return it }
    // 1.0.10 (U1): a failed lookup stays failed for this activity — the
    // flag is set whether the details had no idMal, Jikan found no
    // match, or the network failed, so the Jikan search is not re-run
    // on every episode change.
    if (malIdLookupDone) return null
    val detailsResult = animeRepository.getAnimeDetails(animeId, forceRefresh = false)
    val anime = (detailsResult as? NetworkResult.Success)?.data
    anime?.idMal?.let {
      resolvedMalId = it
      malIdLookupDone = true
      return it
    }
    // The source details gave no idMal (source Anime rows carry
    // idMal == null): fall back to a Jikan title search on the display
    // title. A Persian title cannot match Jikan's Latin titles and
    // yields null — still silent, still no button.
    val found = jikanApiClient.findMalId(animeTitle)
    malIdLookupDone = true
    found?.let { resolvedMalId = it }
    return found
  }

  /**
   * The window the current position falls in (if any) drives the skip
   * button; with auto-skip on, entering a window seeks to its end
   * once. Called from [refreshPositionFromPlayer], i.e. from the 250 ms
   * poll loop and from the player callbacks.
   */
  private fun refreshSkipWindow(positionMs: Long) {
    val window = currentSkipTimes.firstOrNull { positionMs in it.startMs until it.endMs }
    if (window != activeSkipWindow) activeSkipWindow = window
    if (window != null && autoSkipOpeningsState) {
      val key = "$episodeNumber|${window.startMs}"
      if (autoSkippedWindows.add(key)) {
        performSeek(window.endMs)
      }
    }
  }

  // ---- External player (1.0.5, reworked 1.0.16) -------------------------
  // Hands the current episode to another video app through ACTION_VIEW +
  // a system chooser, so MX Player / VLC / mpv-android (or any video
  // app) can play it. The in-app player pauses itself via onPause when
  // the external app comes to the foreground, so nothing keeps playing
  // behind it; returning here resumes from the saved position as usual.
  //
  // 1.0.16 — the LOCAL downloaded file comes first. The subtitle (and
  // every audio track) is already inside the file — Filmjoo and animex
  // files are mkv with an embedded subtitle track — so MX Player only
  // has to be handed the file itself; its own subtitle/audio menus then
  // work (toggle, colour, delay, track switching are MX's UI). The
  // download is a byte copy, so no audio track is ever stripped or
  // downmixed; a file with a single audio track (every Filmjoo file)
  // simply has nothing to switch — that is the source's file, not a
  // missing feature. There is NO intent extra that pre-selects an audio
  // track in MX (verified against MX's official intent doc,
  // sites.google.com/site/mxvpen/api, 2026-12-03): the user switches
  // audio inside MX.
  //
  // Extras sent (verified against the players' own intent docs):
  // - "title" (String): "$animeTitle - $episodeTitle" — all three read it.
  // - "position" (Int, ms): current position. MX Player and mpv-android
  //   document it as Int; VLC's wiki sample uses a Long for the same
  //   key, so VLC starts from the beginning instead (the user can seek
  //   there). One key cannot carry both types, and Int honours two of
  //   the three players.
  // - Subtitles: for a LOCAL file the "subs" extras carry the Persian
  //   sidecar next to the file when one exists (1.0.70; written by the
  //   download worker, or lazily here for downloads finished before
  //   1.0.70) — without a sidecar the embedded track stays the only
  //   subtitle and no "subs" extras are sent. For a stream, "subs" is
  //   only sent when the selected quality carries a separate subtitle
  //   URL (Filmjoo, rarely; the live API returns an empty subtitle_url
  //   for the titles checked), and then only as a LOCAL FileProvider
  //   Uri: MX ignores a remote http Uri in "subs" (that is why the
  //   subtitle never showed before 1.0.16). MX Player and mpv-android
  //   take "subs" (Uri[]) + "subs.enable" (Uri[], the ones shown
  //   immediately — a Uri array, NOT a boolean) + "subs.name"
  //   (String[]) + "subs.filename" (String[]); VLC takes
  //   "subtitles_location" (String, the remote URL, kept from 1.0.10).
  // - Headers are NOT sent: no documented extra carries Referer /
  //   User-Agent to MX Player, VLC or mpv-android. Links that only
  //   work with the in-app headers may therefore fail outside — the
  //   tokenised direct links used here normally do not need them.
  // - MIME type: HLS playlists go as "application/x-mpegURL"; the
  //   container the source really serves decides the rest — Filmjoo and
  //   animex serve mkv bytes behind a .mp4-looking URL, so they go as
  //   "video/x-matroska"; Bolbol serves real mp4. ("video/*" on an mkv
  //   stream hid the embedded subtitle track from MX before 1.0.16.)
  private fun openWithExternalPlayer(subtitleUrl: String? = null) {
    // 1.0.16: the work runs in a coroutine — the local-file lookup is a
    // Room call and a separate subtitle file (streaming case) is fetched
    // over the network; neither may run on the main thread.
    lifecycleScope.launch {
      val option = qualityOptions.getOrNull(selectedQualityIndexState)
      val positionMs =
        if (::exoPlayer.isInitialized) exoPlayer.currentPosition.coerceAtLeast(0L) else 0L
      val title = "$animeTitle - $episodeTitle"

      // The downloaded file for this episode, when it exists and is the
      // same quality as the one playing. The download id is per episode
      // + audio type (no quality in it), so a 480p file must never stand
      // in for a 1080p stream; a file that is already playing is its own
      // option (its URL starts with "file:"), so it always qualifies.
      val downloadId = "${animeId}_ep_${episodeNumber}_${audioType.name}"
      val downloaded = runCatching { downloadDao.getById(downloadId) }.getOrNull()
      val localFile =
        downloaded?.localFilePath?.let(::File)?.takeIf { it.exists() }
          ?.takeIf { downloaded.status == DownloadStatus.COMPLETED.raw }
          ?.takeIf {
            option == null || option.url.startsWith("file:") ||
              downloaded.qualityLabel == option.qualityLabel
          }

      val intent = Intent(Intent.ACTION_VIEW)
      if (localFile != null) {
        // Local file: the container is sniffed from the file's own
        // bytes, not its name — a .mp4 name on mkv bytes (downloads
        // finished before 1.0.16) must not mislead the MIME type.
        val container = detectContainerOf(localFile)
        val uri = FileProvider.getUriForFile(
          this@PlayerActivity,
          "$packageName.fileprovider",
          localFile,
        )
        intent.setDataAndType(uri, container?.mimeType ?: "video/*")
        // 1.0.70: a Persian sidecar next to the file is handed over as
        // "subs" extras, so MX Player shows it by name instead of the
        // dozens of embedded "Animex" tracks. The sidecar is written
        // by the download worker for new downloads; a file downloaded
        // before 1.0.70 gets its sidecar lazily here, on
        // Dispatchers.IO — a failure only logs, and the handoff
        // continues without subs, like before. This runs inside the
        // lifecycleScope coroutine, never on the main thread.
        val sidecar =
          findSubtitleSidecar(localFile)
            ?: runCatching {
              withContext(Dispatchers.IO) { extractPersianSidecar(localFile) }
            }.getOrNull()
        sidecar?.let {
          val sidecarUri = FileProvider.getUriForFile(
            this@PlayerActivity,
            "$packageName.fileprovider",
            it,
          )
          intent.putExtra("subs", arrayOf(sidecarUri))
          intent.putExtra("subs.enable", arrayOf(sidecarUri))
          // The sidecar is Persian, except AniVault's separate English
          // subtitle (its persianName says so); hentai downloads never
          // carry a sidecar (burned-in subtitles or none at all).
          val subtitleNameRes =
            if (downloaded?.sourceName == StreamingSource.ANIVAULT.persianName) {
              R.string.badge_english_sub
            } else {
              R.string.badge_persian_sub
            }
          intent.putExtra("subs.name", arrayOf(getString(subtitleNameRes)))
          intent.putExtra("subs.filename", arrayOf(it.name))
        }
      } else if (option != null) {
        // Streaming: hand over the remote URL with the MIME of the
        // container the source really serves (see the KDoc above).
        val mimeType =
          when {
            option.url.contains(".m3u8", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
            currentSource == StreamingSource.BOLBOL_JAN -> "video/mp4"
            option.url.contains(".mkv", ignoreCase = true) -> "video/x-matroska"
            currentSource == StreamingSource.FILMJOO ||
              currentSource == StreamingSource.ANIMEX -> "video/x-matroska"
            else -> "video/*"
          }
        intent.setDataAndType(Uri.parse(option.url), mimeType)
        // A separate subtitle file is downloaded to the app cache first
        // and handed over as a LOCAL FileProvider Uri (see the KDoc).
        if (!subtitleUrl.isNullOrBlank()) {
          downloadSubtitleToCache(subtitleUrl, option.referer)?.let { (uri, fileName) ->
            intent.putExtra("subs", arrayOf(uri))
            intent.putExtra("subs.enable", arrayOf(uri))
            // 1.0.25: the subtitle track's display name must match the
            // language the source really serves. Filmjoo's separate
            // subtitle is Persian; AniVault and HStream serve English
            // subtitles — labelling those "زیرنویس فارسی" would lie to
            // the external player. The choice keys off the resolved
            // source, not the audio type: every link carries PERSIAN_SUB
            // as the app's "subtitled, not dubbed" marker, so the audio
            // type cannot tell the languages apart.
            val subtitleNameRes =
              if (
                currentSource == StreamingSource.ANIVAULT ||
                  currentSource == StreamingSource.HSTREAM ||
                  // 1.0.56: Oppai.stream serves English .vtt subtitles too.
                  currentSource == StreamingSource.OPPAISTREAM
              ) {
                R.string.badge_english_sub
              } else {
                R.string.badge_persian_sub
              }
            intent.putExtra("subs.name", arrayOf(getString(subtitleNameRes)))
            intent.putExtra("subs.filename", arrayOf(fileName))
          }
          // VLC's own extra (kept from 1.0.10): the remote URL.
          intent.putExtra("subtitles_location", subtitleUrl)
        }
      } else {
        return@launch
      }

      intent.putExtra("title", title)
      intent.putExtra("position", positionMs.toInt())
      intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      try {
        startActivity(
          Intent.createChooser(intent, getString(R.string.player_external_player))
        )
      } catch (e: ActivityNotFoundException) {
        // No video app installed at all (the chooser itself throws):
        // same toast path as the other player failures.
        Toast.makeText(
          this@PlayerActivity,
          getString(R.string.player_external_player_not_found),
          Toast.LENGTH_SHORT,
        ).show()
      }
    }
  }

  /**
   * 1.0.16: downloads a separate subtitle file (only Filmjoo ever sends
   * one) into the app cache and returns its FileProvider Uri + file
   * name, or null on any failure. MX Player ignores a remote http Uri
   * in the "subs" extra, so the file must be local. Never throws and
   * never blocks playback: a failure just means no subtitle extra is
   * sent. The cache file is private to the app (never shown to the
   * user as a sidecar .srt next to the video).
   */
  private suspend fun downloadSubtitleToCache(
    subtitleUrl: String,
    referer: String = "",
  ): Pair<Uri, String>? {
    return runCatching {
      withContext(Dispatchers.IO) {
        val rawName = subtitleUrl.substringAfterLast('/').substringBefore('?')
        val fileName = rawName
          .replace(Regex("[^a-zA-Z0-9._-]"), "_")
          .takeIf { it.contains('.') } ?: "subtitle.srt"
        val dir = File(cacheDir, "subtitles").apply { mkdirs() }
        val file = File(dir, fileName)
        // 1.0.60: some subtitle CDNs (HStream's rotating stream
        // domains) reject bare requests — send the video page as
        // Referer (or the subtitle host's own origin when the page
        // is unknown) and a browser User-Agent, like the stream
        // fetches do. The Oppai .vtt probe (2026-12-04) answers a
        // bare request fine — these headers are belt and braces.
        val pageReferer =
          referer.takeIf { it.isNotBlank() }
            ?: runCatching {
              java.net.URI(subtitleUrl).let { "${it.scheme}://${it.host}/" }
            }.getOrNull().orEmpty()
        val request =
          Request.Builder()
            .url(subtitleUrl)
            .header("User-Agent", CHROME_USER_AGENT)
            .apply { if (pageReferer.isNotBlank()) header("Referer", pageReferer) }
            .build()
        NetworkModule.provideStreamingOkHttpClient().newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext null
          val body = response.body ?: return@withContext null
          file.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        if (!file.exists() || file.length() == 0L) return@withContext null
        val uri = FileProvider.getUriForFile(
          this@PlayerActivity,
          "$packageName.fileprovider",
          file,
        )
        uri to fileName
      }
    }.getOrNull()
  }

  private fun applyBrightness(value: Float) {
    val params = window.attributes
    params.screenBrightness = value.coerceIn(0.05f, 1f)
    window.attributes = params
  }

  private fun applySubtitlesEnabled(enabled: Boolean) {
    subtitlesEnabledState = enabled
    if (::trackSelector.isInitialized) {
      trackSelector.parameters =
        trackSelector.buildUponParameters()
          .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
          .build()
    }
  }

  /** Re-applies the Data Saver 480p cap with the current [dataSaverEnabled] value. */
  private fun applyDataSaverTrackLimit() {
    if (!::trackSelector.isInitialized) return
    trackSelector.parameters =
      trackSelector.buildUponParameters()
        .apply {
          if (dataSaverEnabled) {
            setMaxVideoSize(854, 480)
          } else {
            setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
          }
        }
        .build()
  }

  // ---- Audio language (1.0.11) ---------------------------------------
  // No source states a stream's audio language, so the real language
  // choice happens here, on the file's own audio tracks. The Settings
  // preference is a soft ExoPlayer preference (preferredAudioLanguage):
  // when the file has a track in that language ExoPlayer picks it, and
  // when it does not, the file's default track plays — never silence.
  // A manual pick in the player overrides the preference for this
  // episode only (an explicit TrackSelectionOverride on the group; a
  // new episode brings new track-group objects, so the stale override
  // simply does not apply there and the preference stands).
  private fun applyAudioLanguagePreference() {
    if (!::trackSelector.isInitialized) return
    trackSelector.parameters =
      trackSelector.buildUponParameters()
        .setPreferredAudioLanguage(preferredAudioLanguageState.exoLanguage)
        // 1.0.11: same soft preference for subtitles — when a file
        // carries several text tracks, the Persian one is picked.
        .setPreferredTextLanguage("fa")
        .build()
  }

  /**
   * Rebuilds the audio picker state from the player's current tracks.
   * Called from onTracksChanged (new episode / quality / source) and
   * after a manual pick. A track's language comes from the file itself
   * (mkv reports 3-letter codes like "jpn"/"eng" — see
   * [normalizeAudioLanguageCode]); the selected track is the one the
   * selector currently has. With no audio tracks at all both states
   * stay empty/null and the UI hides the audio row.
   */
  private fun refreshAudioTracks() {
    if (!::exoPlayer.isInitialized) return
    val tracks = exoPlayer.currentTracks
    val found = ArrayList<PlayerAudioTrack>()
    var selected: PlayerAudioTrack? = null
    for ((groupIndex, group) in tracks.groups.withIndex()) {
      if (group.type != C.TRACK_TYPE_AUDIO) continue
      for (index in 0 until group.length) {
        if (!group.isTrackSupported(index)) continue
        val format = group.getTrackFormat(index)
        val track =
          PlayerAudioTrack(
            groupIndex = groupIndex,
            trackIndex = index,
            language = format.language,
            label = format.label,
          )
        found += track
        if (group.isTrackSelected(index)) selected = track
      }
    }
    audioTracksState = found
    currentAudioTrackState = selected
  }

  /**
   * Manual audio pick from the player sheet. Sets an explicit override
   * on the track's group, so the choice survives rebuffers and quality
   * changes within this episode; a null track clears the override and
   * returns to the Settings preference. The override is per-episode by
   * construction (see [applyAudioLanguagePreference]).
   */
  private fun selectAudioTrack(track: PlayerAudioTrack?) {
    if (!::trackSelector.isInitialized || !::exoPlayer.isInitialized) return
    if (track == null) {
      trackSelector.parameters =
        trackSelector.buildUponParameters()
          .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
          .build()
      manualAudioOverride = false
    } else {
      val group = exoPlayer.currentTracks.groups.getOrNull(track.groupIndex) ?: return
      if (group.type != C.TRACK_TYPE_AUDIO) return
      val override = TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex)
      trackSelector.parameters =
        trackSelector.buildUponParameters()
          .setOverrideForType(override)
          .build()
      manualAudioOverride = true
    }
    refreshAudioTracks()
  }

  // ---- Buffer watchdog (1.0.4) -------------------------------------------
  // ExoPlayer can sit in STATE_BUFFERING forever without ever raising
  // onPlayerError (stalled network, dead HLS playlist); before 1.0.4 the
  // spinner just spun. The watchdog fires after 30s of *continuous*
  // buffering and reuses the exact onPlayerError fallback: try another
  // quality that has not failed yet, and only when none is left show the
  // existing error card (with its retry button) via errorMessageState.
  // No new blocking dialog; the subtitle cue buffer, gestures, quality /
  // speed / lock controls are untouched by this section.
  private fun noteBufferingStarted() {
    if (bufferingStartedAtMs == null) {
      val nowMs = SystemClock.elapsedRealtime()
      bufferingStartedAtMs = nowMs
      bufferingLastProgressAtMs = nowMs
      bufferingLastBufferedPositionMs = -1L
    }
    if (bufferingWatchdogJob?.isActive != true) {
      startBufferingWatchdogJob()
    }
  }

  /**
   * fix194: the first quality keeps the full 30 s leash (slow networks
   * are real), but once one quality has already stalled or errored at
   * the very start of playback, the remaining links of the same resolve
   * (same host family, same IP-bound token) get 15 s each — five links
   * at 30 s was a 150 s spinner before any recovery even started.
   * Mid-playback rebuffers (position past the start) keep 30 s.
   */
  private fun bufferingWatchdogTimeoutMs(): Long {
    val atStart =
      !::exoPlayer.isInitialized || exoPlayer.currentPosition <= 5_000L
    return if (failedQualityIndices.isEmpty() || !atStart) {
      BUFFERING_WATCHDOG_TIMEOUT_MS
    } else {
      FALLBACK_BUFFERING_WATCHDOG_TIMEOUT_MS
    }
  }

  /**
   * fix258: progress-based watchdog. The old job fired after a flat
   * 30 s (15 s for fallback links at the start) of BUFFERING even
   * when bytes were still arriving — on a slow VPN/worker route a
   * stream can download steadily yet need longer than that to reach
   * the resume threshold, and rotating quality then threw the
   * buffered media away and restarted the wait on another link.
   * Now the clock that matters is time since the buffered position
   * last advanced by at least 1 s of media, polled every 5 s; the
   * stall timeouts themselves are unchanged. A hard cap of 4x the
   * stall timeout still bounds one buffering episode, so a stream
   * trickling forever cannot spin the loading UI without end.
   * While the user has paused, no rotation happens at all: the
   * stall clock is held, so a backgrounded pause cannot switch
   * quality (and unpause) behind the user's back.
   */
  private fun startBufferingWatchdogJob() {
    bufferingWatchdogJob =
      lifecycleScope.launch {
        while (isActive) {
          delay(BUFFERING_WATCHDOG_POLL_MS)
          if (!::exoPlayer.isInitialized) return@launch
          if (!isBufferingState || errorMessageState != null) return@launch
          val startedAt = bufferingStartedAtMs ?: return@launch
          val nowMs = SystemClock.elapsedRealtime()
          // A source-level re-resolve keeps its own hard deadline;
          if (sourceFallbackJob?.isActive == true) {
            if (nowMs - sourceFallbackStartedAtMs >= SOURCE_FALLBACK_TIMEOUT_MS) {
              onBufferingWatchdogTimeout()
              return@launch
            }
            continue
          }
          if (!exoPlayer.playWhenReady) {
            // Hold both clocks: the hard cap must not fire the
            bufferingStartedAtMs = nowMs
            bufferingLastProgressAtMs = nowMs
            bufferingLastBufferedPositionMs = -1L
            continue
          }
          val sampleMs =
            maxOf(exoPlayer.bufferedPosition, exoPlayer.currentPosition)
              .coerceAtLeast(0L)
          if (bufferingLastBufferedPositionMs < 0L) {
            bufferingLastBufferedPositionMs = sampleMs
          } else if (sampleMs >= bufferingLastBufferedPositionMs + 1_000L) {
            bufferingLastBufferedPositionMs = sampleMs
            bufferingLastProgressAtMs = nowMs
          }
          val timeoutMs = bufferingWatchdogTimeoutMs()
          val stallMs = nowMs - (bufferingLastProgressAtMs ?: startedAt)
          val totalMs = nowMs - startedAt
          if (stallMs >= timeoutMs || totalMs >= timeoutMs * 4L) {
            onBufferingWatchdogTimeout()
            return@launch
          }
        }
      }
  }

  /** A new load is a new buffering episode: restart the clock for it. */
  private fun restartBufferingWatchdog() {
    bufferingWatchdogJob?.cancel()
    bufferingWatchdogJob = null
    val nowMs = SystemClock.elapsedRealtime()
    bufferingStartedAtMs = nowMs
    bufferingLastProgressAtMs = nowMs
    // -1: the next poll takes a fresh baseline. Restart is called
    bufferingLastBufferedPositionMs = -1L
    startBufferingWatchdogJob()
  }

  private fun resetBufferingWatchdog() {
    bufferingWatchdogJob?.cancel()
    bufferingWatchdogJob = null
    bufferingStartedAtMs = null
    bufferingLastProgressAtMs = null
    bufferingLastBufferedPositionMs = -1L
  }

  private fun onBufferingWatchdogTimeout() {
    if (!::exoPlayer.isInitialized) return
    // The job can fire a little early if BUFFERING was re-entered without
    // an exit event: only act once 30s of continuous buffering really passed.
    val startedAt = bufferingStartedAtMs ?: return
    val elapsedMs = SystemClock.elapsedRealtime() - startedAt
    val timeoutMs = bufferingWatchdogTimeoutMs()
    if (elapsedMs < timeoutMs) {
      bufferingWatchdogJob =
        lifecycleScope.launch {
          delay(timeoutMs - elapsedMs)
          onBufferingWatchdogTimeout()
        }
      return
    }
    if (!isBufferingState || errorMessageState != null) return
    // 1.0.10: a source-level re-resolve is already running — give it
    // another window instead of acting on the stale (exhausted) qualities.
    // fix194: but only up to a hard deadline. Before, this re-armed
    // forever, so a hung re-resolve (dead worker list, stalled source)
    // spun the loading UI with no end and no error. Past the deadline
    // the chain is abandoned (generation bump makes its late result a
    // no-op) and the honest error card shows with its retry button.
    if (sourceFallbackJob?.isActive == true) {
      val resolveElapsedMs =
        SystemClock.elapsedRealtime() - sourceFallbackStartedAtMs
      if (resolveElapsedMs >= SOURCE_FALLBACK_TIMEOUT_MS) {
        sourceFallbackGeneration++
        sourceFallbackJob?.cancel()
        sourceFallbackJob = null
        isBufferingState = false
        errorMessageState = getString(sourceFallbackErrorRes)
        return
      }
      restartBufferingWatchdog()
      return
    }
    // Stop the clock first: the fallback load restarts it for the new quality.
    resetBufferingWatchdog()
    // fix258: a mid-playback stall with zero buffered progress for
    val stalledPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
    if (stalledPositionMs > 5_000L && trySameQualityRetry(error = null, maxRetries = 1)) {
      return
    }
    if (tryFallbackToNextQuality()) {
      // Non-blocking toast (same pattern as the up-next failure toast):
      // playback continues on the next quality, the user just knows why.
      Toast.makeText(
        this,
        getString(R.string.player_buffering_timeout_fallback),
        Toast.LENGTH_SHORT,
      ).show()
    } else {
      // 1.0.10: every quality stalled or failed — re-resolve the same
      // episode with the failed source excluded. The existing
      // buffering-timeout UI stays up while retrying; the error card
      // (player_buffering_timeout) only shows if the re-resolve runs
      // out of sources too.
      startSourceLevelFallback(R.string.player_buffering_timeout)
    }
  }

  /** fix199: true when the playback error chain carries HTTP 403. */
  private fun isHttpForbidden(error: PlaybackException): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
      if (cause is HttpDataSource.InvalidResponseCodeException &&
        cause.responseCode == 403
      ) {
        return true
      }
      cause = cause.cause
    }
    return false
  }

  /**
   * Shared by onPlayerError and the buffer watchdog: marks the current
   * quality failed and loads the first quality that has not failed yet,
   * resuming from the current position. Returns false when no untried
   * quality is left (caller shows the error card instead).
   */
  private fun tryFallbackToNextQuality(): Boolean {
    failedQualityIndices += selectedQualityIndexState
    val nextIndex = qualityOptions.indices.firstOrNull { it !in failedQualityIndices }
      ?: return false
    val resumePos =
      if (::exoPlayer.isInitialized) exoPlayer.currentPosition.coerceAtLeast(0L) else 0L
    selectedQualityIndexState = nextIndex
    // fix258: an automatic fallback must not unpause a player the
    loadQualityAtIndex(
      nextIndex,
      startPositionMs = resumePos,
      autoPlay = !::exoPlayer.isInitialized || exoPlayer.playWhenReady,
    )
    return true
  }

  private fun resetSameQualityRetries() {
    sameQualityRetryCount = 0
    sameQualityRetryIndex = -1
    sameQualityRetryAnchorMs = -1L
  }

  /**
   * fix258: true for failures a reload of the same link can plausibly
   * fix — connection failure / timeout / unspecified IO, and HTTP
   * 408 or 5xx. Everything else (403/404 and other 4xx, parsing,
   * decoder, DRM, file errors) keeps the existing immediate
   * quality/source rotation: retrying those only delays recovery.
   * A null [error] is the watchdog stall path, which has no
   * exception; the caller gates it to mid-playback.
   */
  private fun isTransientPlaybackError(error: PlaybackException?): Boolean {
    if (error == null) return true
    when (error.errorCode) {
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
      PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
      PlaybackException.ERROR_CODE_TIMEOUT -> return true
    }
    var cause: Throwable? = error
    while (cause != null) {
      if (cause is HttpDataSource.InvalidResponseCodeException) {
        return cause.responseCode == 408 || cause.responseCode in 500..599
      }
      cause = cause.cause
    }
    return false
  }

  /**
   * fix258: reload the SAME quality at the same position, at most
   * [SAME_QUALITY_MAX_RETRIES] times per stall anchor, before the
   * caller rotates quality/source. Local files never retry (a local
   * IO error is not a network hiccup). The budget resets when
   * playback moves 15 s past the anchor (refreshPositionFromPlayer)
   * or on a manual quality pick / retry / episode change.
   */
  private fun trySameQualityRetry(
    error: PlaybackException?,
    maxRetries: Int = SAME_QUALITY_MAX_RETRIES,
  ): Boolean {
    if (!::exoPlayer.isInitialized) return false
    if (!isTransientPlaybackError(error)) return false
    val option = qualityOptions.getOrNull(selectedQualityIndexState) ?: return false
    if (!option.url.startsWith("http://", ignoreCase = true) &&
      !option.url.startsWith("https://", ignoreCase = true)
    ) {
      return false
    }
    val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
    if (sameQualityRetryIndex != selectedQualityIndexState ||
      sameQualityRetryAnchorMs < 0L ||
      kotlin.math.abs(resumePos - sameQualityRetryAnchorMs) > 20_000L
    ) {
      sameQualityRetryCount = 0
      sameQualityRetryIndex = selectedQualityIndexState
      sameQualityRetryAnchorMs = resumePos
    }
    if (sameQualityRetryCount >= maxRetries) return false
    sameQualityRetryCount++
    loadQualityAtIndex(
      selectedQualityIndexState,
      startPositionMs = resumePos,
      autoPlay = exoPlayer.playWhenReady,
    )
    return true
  }

  // ---- Source-level fallback (1.0.10, DESIGN.md Section 6) --------------
  // The 1.0.8 gap: when every quality of the current source stalls or
  // errors, the player used to stop at the error card even though another
  // source might serve the same episode. The chain is now quality
  // fallback first, then ONE re-resolve per remaining source with the
  // failed source excluded. No new user-visible source names anywhere:
  // the retry shows the existing buffering UI and the error card only
  // appears when no source is left.

  /**
   * The [StreamingSource] for an internal (never displayed) Persian
   * source name — the reverse of [StreamingSource.persianName]. The three
   * live sources map, plus the adults name (both adult sources share the
   * persianName "بزرگسالان" — HANIME wins the tie, see below); anything
   * else (including a blank name, which is what the details screen
   * currently passes) yields null.
   */
  private fun sourceFromPersianName(name: String): StreamingSource? =
    when (name) {
      StreamingSource.FILMJOO.persianName -> StreamingSource.FILMJOO
      StreamingSource.BOLBOL_JAN.persianName -> StreamingSource.BOLBOL_JAN
      StreamingSource.ANIMEX.persianName -> StreamingSource.ANIMEX
      // 1.0.22: both adult sources share the persianName "بزرگسالان"
      // (see StreamingSource) and the details screen launches the
      // player with it — until now this mapped to null, so every adult
      // launch started with currentSource == null and a watchdog
      // timeout during the slow resolve gave up with the error card
      // instead of falling back. HANIME wins the tie: it is the
      // primary source, and the fallback excludes it on failure, so a
      // re-resolve then serves WatchHentai.
      StreamingSource.HANIME.persianName -> StreamingSource.HANIME
      else -> null
    }

  /**
   * 1.0.55: the exact [StreamingSource] the details screen resolved,
   * carried in the intent as [EXTRA_SOURCE_ID] (the enum name). The
   * persianName cannot do this job for adults — all twelve adult
   * sources share "بزرگسالان" — so without this the player always
   * guessed HANIME and the source-level fallback excluded the wrong
   * source. Unknown or blank names yield null and the old
   * persianName / host-guess paths run as before.
   */
  private fun sourceFromId(name: String): StreamingSource? =
    runCatching { StreamingSource.valueOf(name) }.getOrNull()

  /**
   * Best-effort source guess from a stream URL's host, used only when
   * the launch intent carried no source identity (DetailsScreen passes
   * an empty sourceName today). The authoritative path is the intent
   * extra — this only keeps the first episode's fallback working until
   * that is wired (see REPORT.md). Hosts are the ones the sources
   * stream from: Filmjoo serves from its own domain, Animex from its
   * file hosts, Bolbol Jan from its upload/file hosts, Hanime from
   * hanime.tv / hanime-cdn.com / the Highwinds CDN host, WatchHentai
   * from hstorage.xyz.
   */
  private fun sourceFromStreamUrl(url: String?): StreamingSource? {
    val host =
      runCatching { Uri.parse(url.orEmpty()).host.orEmpty().lowercase() }.getOrDefault("")
    if (host.isBlank()) return null
    return when {
      "filmjo" in host -> StreamingSource.FILMJOO
      "animex" in host || "hollowofthealley" in host -> StreamingSource.ANIMEX
      "uuploadi" in host || "tcenteri" in host -> StreamingSource.BOLBOL_JAN
      // 1.0.22: adult stream hosts. Hanime m3u8s come from hanime.tv /
      // hanime-cdn.com or the Highwinds CDN host the handshake returns
      // (m3u8s.highwinds-cdn.com); WatchHentai MP4s come from
      // hstorage.xyz. Without these, an adult launch whose intent
      // carried no source name also started with currentSource == null.
      "hanime" in host || "highwinds-cdn" in host || "m3u8s" in host ->
        StreamingSource.HANIME
      "watchhentai" in host || "hstorage" in host -> StreamingSource.WATCHHENTAI
      else -> null
    }
  }

  /**
   * Last resort when every quality of the current source stalled or
   * errored: re-resolve the SAME episode with the failed source excluded
   * and play whatever another source returns, resuming from the current
   * position. One retry per remaining source — [excludedSources] grows
   * by one source per attempt, so each source is excluded at most once
   * and the chain ends when no source is left. While retrying, the
   * existing buffering UI stays up (isBufferingState = true, no error
   * card); the watchdog is re-armed for the re-resolve itself, and the
   * watchdog-timeout and player-error paths ignore the old stream while
   * a re-resolve is in flight. [fallbackErrorRes] is the error
   * card shown only when the re-resolve also fails
   * (player_error_default for a playback error,
   * player_buffering_timeout for a watchdog timeout).
   */
  /**
   * 1.0.24: identity proof at the player — the served title (the title
   * the winning source itself reported for the links it returned) must
   * be the title the user asked for, in either direction at the
   * streaming threshold (0.80, see [TitleNormalizer.isDuplicate]).
   * A blank served title is unknown, never a mismatch: it plays as
   * before, so a source that reports no title can never be blocked by
   * missing metadata. The repository already verifies every resolve
   * the same way; this is the second line, so the player never plays
   * a mismatched title even if a future resolver path forgets.
   */
  private fun servedTitleMatches(expectedTitle: String, links: List<StreamLink>): Boolean {
    val served =
      links.firstOrNull { it.isDirectHlsOrVideo }?.matchedTitle
        ?: links.firstOrNull()?.matchedTitle
    if (served.isNullOrBlank() || expectedTitle.isBlank()) return true
    return TitleNormalizer.isDuplicate(expectedTitle, served)
  }

  private fun startSourceLevelFallback(
    @StringRes fallbackErrorRes: Int,
    allowFreshResolve: Boolean = true,
  ) {
    if (sourceFallbackJob?.isActive == true) return
    val failedSource = currentSource
    if (failedSource == null || failedSource in excludedSources) {
      isBufferingState = false
      errorMessageState = getString(fallbackErrorRes)
      return
    }
    // The existing buffering-timeout UI state while retrying: the
    // spinner pill stays up, no error card yet.
    isBufferingState = true
    errorMessageState = null
    // fix194: the watchdog deadline for this chain (see
    // onBufferingWatchdogTimeout) and the error card it shows.
    sourceFallbackErrorRes = fallbackErrorRes
    sourceFallbackStartedAtMs = SystemClock.elapsedRealtime()
    val generation = ++sourceFallbackGeneration
    // Re-arm (not just reset) the watchdog for the re-resolve itself: a
    // plain reset would leave no clock running while the old stream sits
    // in BUFFERING, so a hung re-resolve would spin forever. If the
    // re-resolve outlasts the window, the timeout sees the job in
    // flight and re-arms — up to the fix194 hard deadline (see above).
    restartBufferingWatchdog()
    sourceFallbackJob =
      lifecycleScope.launch {
        // fix194: FIRST one fresh resolve of the SAME source, once per
        // episode attempt. Adult media tokens are IP-bound (Eporner
        // animation proven live): if resolve and media left through
        // different exits (VPN bypass flipping, a dead worker failing
        // over to a public backup), every link of the first resolve is
        // rejected or stalls, and excluding the source can never help —
        // for animation it returns SourceUnavailable at once. A fresh
        // resolve mints links bound to the route media will take now.
        // Identity mismatches pass allowFreshResolve = false: the wrong
        // title is excluded immediately, never re-resolved.
        if (allowFreshResolve && !freshResolveTried) {
          freshResolveTried = true
          val freshOk =
            withTimeoutOrNull(SOURCE_FALLBACK_TIMEOUT_MS) {
              reResolveExcludingFailedSource(generation)
            } == true
          if (freshOk) return@launch
          if (generation != sourceFallbackGeneration) return@launch
        }
        excludedSources += failedSource
        val ok =
          withTimeoutOrNull(SOURCE_FALLBACK_TIMEOUT_MS) {
            reResolveExcludingFailedSource(generation)
          } == true
        if (!ok && generation == sourceFallbackGeneration) {
          isBufferingState = false
          errorMessageState = getString(fallbackErrorRes)
        }
      }
  }

  /**
   * Re-resolves the current episode with [excludedSources] excluded and
   * loads the result. Returns false when the re-resolve failed, returned
   * no direct link, or (defensively) returned an excluded source again.
   * Same-episode state is kept: skip windows are NOT re-fetched and the
   * position resumes where playback stalled. The watchdog is restarted
   * by [loadQualityAtIndex] for the new stream.
   */
  private suspend fun reResolveExcludingFailedSource(generation: Int): Boolean {
    val detailsResult = animeRepository.getAnimeDetails(animeId, forceRefresh = false)
    val anime = (detailsResult as? NetworkResult.Success)?.data ?: return false
    val streamResult =
      animeRepository.resolveEpisodeStreams(
        anime = anime,
        episodeNumber = episodeNumber,
        audioType = audioType,
        seasonNumber = seasonNumber,
        // 1.0.11: the re-resolve keeps the audio preference too.
        preferredAudioLanguage = preferredAudioLanguageState.exoLanguage,
        excludedSources = excludedSources.toSet(),
      )
    val resolved = (streamResult as? NetworkResult.Success)?.data ?: return false
    // Defensive: the resolver must never hand back an excluded source.
    if (resolved.activeSource in excludedSources) return false
    // 1.0.24: identity proof — the re-resolve is verified the same way
    // as the first resolve; a mismatch ends the chain with the error
    // card instead of playing a different title.
    if (!servedTitleMatches(anime.displayTitle, resolved.links)) return false
    // fix194: the chain was abandoned while resolving (deadline,
    // manual retry, episode change) — never load over the new state.
    if (generation != sourceFallbackGeneration) return false
    val directLinks = resolved.links.filter { it.isDirectHlsOrVideo }
    if (directLinks.isNotEmpty()) {
      val resumePos =
        if (::exoPlayer.isInitialized) exoPlayer.currentPosition.coerceAtLeast(0L) else 0L
      val options =
        directLinks.map { link ->
          PlayerQualityOption(
            url = link.url,
            qualityLabel = link.qualityLabel,
            referer = link.headers["Referer"].orEmpty(),
            userAgent =
              link.headers["User-Agent"].orEmpty().ifBlank {
                JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
              },
            subtitleUrl = link.subtitleUrl,
          )
        }
      sourceName = resolved.activeSource.persianName
      currentSource = resolved.activeSource
      qualityOptions = options
      selectedQualityIndexState =
        selectPreferredQualityIndex(
          options = options,
          preferredLabel = preferredQualityLabel,
          dataSaver = dataSaverEnabled,
        )
      failedQualityIndices.clear()
      resetSameQualityRetries()
      // fix258: a re-resolve finishing while the user has paused
      loadQualityAtIndex(
        selectedQualityIndexState,
        startPositionMs = resumePos,
        autoPlay = !::exoPlayer.isInitialized || exoPlayer.playWhenReady,
      )
      return true
    }
    val embedLink = resolved.links.firstOrNull()
    if (embedLink != null) {
      startActivity(
        WebViewPlayerActivity.createIntent(
          context = this@PlayerActivity,
          url = embedLink.url,
          title = "$animeTitle - $episodeTitle",
          sourceName = resolved.activeSource.persianName,
          referer = embedLink.headers["Referer"].orEmpty(),
        )
      )
      finish()
      return true
    }
    return false
  }

  private fun loadQualityAtIndex(
    index: Int,
    startPositionMs: Long,
    autoPlay: Boolean = true,
  ) {
    val option = qualityOptions.getOrNull(index) ?: return
    errorMessageState = null
    isBufferingState = true
    // 1.0.41: adult playback bytes can come from hosts the static worker
    // list does not know (embed-page MP4 hosts, rotated CDNs) — remember
    // this adult stream's host so the interceptor routes it through
    // the worker. Gated on the current source: normal anime never lands here.
    if (currentSource?.isAdultSource == true) {
      AdultHosts.rememberStreamHost(option.url, currentSource)
      // 1.0.60: the separate subtitle lives on its own host (HStream
      // .ass / Oppai .vtt) — register it too, so the subtitle
      // download in openWithExternalPlayer is routed through the
      // adult worker like the stream itself.
      AdultHosts.rememberStreamHost(option.subtitleUrl, currentSource)
    }
    // 1.0.4: a new load is a new buffering episode — restart the watchdog
    // clock for it (placed after the null return: no media, no watchdog).
    restartBufferingWatchdog()

    val headers = buildMap {
      if (option.referer.isNotBlank()) put("Referer", option.referer)
      if (option.userAgent.isNotBlank()) put("User-Agent", option.userAgent)
    }
    okHttpDataSourceFactory.setDefaultRequestProperties(headers)

    val mediaItemBuilder = MediaItem.Builder().setUri(option.url)
    // fix228: separate subtitle file (Filmjoo Persian; HStream /
    // Oppai English) now loads in the internal player too, not
    // only in the external one. Same data-source factory, so
    // the Referer/UA headers and the adult-host routing above
    // apply to the subtitle fetch as well. Unknown extensions
    // are skipped instead of guessed; a subtitle load failure
    // does not stop the video (Media3 reports it separately),
    // and the existing text-track switch controls it.
    val subtitleUrl = option.subtitleUrl?.takeIf { it.isNotBlank() }
    if (subtitleUrl != null) {
      val subtitleMime =
        when (
          subtitleUrl.substringBefore('?').substringBefore('#')
            .substringAfterLast('.', "").lowercase()
        ) {
          "srt" -> MimeTypes.APPLICATION_SUBRIP
          "vtt" -> MimeTypes.TEXT_VTT
          "ass", "ssa" -> MimeTypes.TEXT_SSA
          "ttml", "xml" -> MimeTypes.APPLICATION_TTML
          else -> null
        }
      if (subtitleMime != null) {
        mediaItemBuilder.setSubtitleConfigurations(
          listOf(
            MediaItem.SubtitleConfiguration.Builder(
              android.net.Uri.parse(subtitleUrl)
            )
              .setMimeType(subtitleMime)
              .setLanguage(
                if (currentSource?.isAdultSource == true) "en" else "fa"
              )
              .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
              .build()
          )
        )
      }
    }
    if (option.url.contains(".m3u8", ignoreCase = true) ||
      option.url.startsWith("data:application/vnd.apple.mpegurl")
    ) {
      mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
    }

    exoPlayer.setMediaItem(mediaItemBuilder.build(), startPositionMs.coerceAtLeast(0L))
    exoPlayer.prepare()
    // fix258: automatic recovery loads pass the user's current
    exoPlayer.playWhenReady = autoPlay
  }

  private fun applyFullscreenMode(enabled: Boolean) {
    requestedOrientation =
      if (enabled) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (enabled) {
      controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
      controller.show(WindowInsetsCompat.Type.systemBars())
    }
  }

  // ---- Seek: position / duration / seekability ---------------------------

  /**
   * Single place that reads the real player state into the UI state.
   * Duration comes from the player only when it is known (> 0); some of
   * these HLS playlists report TIME_UNSET, in which case the effective
   * duration is the furthest reachable point (buffered end / furthest
   * position seen) so the seek bar and the times stay usable instead of
   * freezing at 00:00 — that was the 1.0.1 bug (see NOTES.md).
   */
  private fun refreshPositionFromPlayer() {
    if (!::exoPlayer.isInitialized) return
    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
    currentPositionMsState = pos
    // fix258: playing 15 s past a same-quality retry anchor proves
    if (sameQualityRetryCount > 0 &&
      sameQualityRetryAnchorMs >= 0L &&
      pos > sameQualityRetryAnchorMs + 15_000L
    ) {
      resetSameQualityRetries()
    }
    if (pos > maxSeenPositionMs) maxSeenPositionMs = pos
    val dur = exoPlayer.duration
    if (dur > 0L) durationMsState = dur
    val buffered = exoPlayer.bufferedPosition.coerceAtLeast(0L)
    effectiveDurationMsState =
      if (durationMsState > 0L) durationMsState
      else maxOf(buffered, maxSeenPositionMs, pos)
    isSeekableState =
      exoPlayer.playbackState != Player.STATE_IDLE &&
        exoPlayer.currentTimeline.windowCount > 0
    if (seekTargetMsState >= 0L) {
      val reached = kotlin.math.abs(pos - seekTargetMsState) <= 1_000L
      val timedOut = System.currentTimeMillis() - seekTargetSetAtMs > 4_000L
      if (reached || timedOut) seekTargetMsState = -1L
    }
    // fix258: active cues are a pure function of position (offset /
    if (pos != lastCueRefreshPositionMs) {
      lastCueRefreshPositionMs = pos
      refreshDisplayedCues(pos)
    }
    // 1.0.5: skip button / auto-skip follow the current position.
    refreshSkipWindow(pos)
  }

  /** Furthest point a seek may land on. Unknown duration (live-window HLS)
   * clamps to the buffered end, so a +10s jump can never seek into the void
   * and stall playback — the other half of the 1.0.1 seek bug. */
  private fun seekableEndMs(): Long {
    val dur = exoPlayer.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
    if (dur != Long.MAX_VALUE) return dur
    return maxOf(exoPlayer.bufferedPosition, exoPlayer.currentPosition).coerceAtLeast(0L)
  }

  private fun isPlayerSeekable(): Boolean {
    if (!::exoPlayer.isInitialized) return false
    if (exoPlayer.playbackState == Player.STATE_IDLE) return false
    return exoPlayer.currentTimeline.windowCount > 0
  }

  private fun performSeek(targetMs: Long) {
    val target = targetMs.coerceAtLeast(0L)
    if (!isPlayerSeekable()) {
      // Player has no timeline yet (still loading / switching quality):
      // remember the seek and apply it the moment the player is READY
      // instead of dropping it (the old code sought into the void).
      pendingSeekMs = target
      seekTargetMsState = target
      seekTargetSetAtMs = System.currentTimeMillis()
      return
    }
    val clamped = target.coerceIn(0L, seekableEndMs())
    exoPlayer.seekTo(clamped)
    seekTargetMsState = clamped
    seekTargetSetAtMs = System.currentTimeMillis()
    refreshDisplayedCues(exoPlayer.currentPosition.coerceAtLeast(0L))
  }

  private fun applyPendingSeekIfAny() {
    val pending = pendingSeekMs ?: return
    pendingSeekMs = null
    performSeek(pending)
  }

  // ---- Subtitle cue scheduler --------------------------------------------

  /** A decoded cue plus the player position at which it was delivered. */
  private data class BufferedCue(val cue: Cue, val startMs: Long)

  private fun cueKey(entry: BufferedCue): String = "${entry.startMs}|${entry.cue.text}"

  private fun cueStartMs(entry: BufferedCue): Long = entry.startMs.coerceAtLeast(0L)

  /**
   * 1.0.60 (overlap fix): Media3 1.5.1 Cue has no end time, so a cue's
   * end is derived — it ends when the NEXT cue starts, capped at
   * [maxLineDurationMsState] for the last one. Two cues delivered at
   * the same position keep the full window: they are one subtitle
   * event (e.g. a two-line block), not two overlapping lines. The old
   * rule showed every cue for a flat 5s, so any two lines less than
   * 5s apart piled on top of each other on screen.
   *
   * Which buffered cues are on screen at [positionMs] after the sync
   * offset is applied. Positive offsets are exact (the cue is buffered and
   * simply shown later); negative offsets can only show a cue once the
   * renderer has delivered it, so a cue shifted earlier still appears at
   * its delivery time at the earliest — see NOTES.md.
   */
  private fun refreshDisplayedCues(positionMs: Long) {
    val offset = subtitleOffsetMsState
    val maxLineMs = maxLineDurationMsState.coerceIn(2_000L, 8_000L)
    val sorted = subtitleCueBuffer.sortedBy { cueStartMs(it) }
    fun effectiveEndMs(entry: BufferedCue): Long {
      val start = cueStartMs(entry)
      val nextStart = sorted.firstOrNull { cueStartMs(it) > start }?.let { cueStartMs(it) }
      return if (nextStart != null) minOf(start + maxLineMs, nextStart) else start + maxLineMs
    }
    subtitleCueBuffer.removeAll { entry ->
      positionMs > effectiveEndMs(entry) + offset + 2_000L
    }
    val active =
      sorted.filter { entry ->
        val startMs = cueStartMs(entry)
        val endMs = effectiveEndMs(entry)
        positionMs in (startMs + offset)..(endMs + offset)
      }.map { it.cue }
    if (active != displayedCuesState) displayedCuesState = active
  }

  /**
   * Builds the progress row to persist, or null when there is nothing worth saving.
   * M-P2: a position within 5s of the end counts as finished, so continue-watching
   * never resumes at the very end of an episode.
   */
  private fun buildProgressToPersist(): ContinueWatchingProgress? {
    // 1.0.11: the guard used to be `animeId <= 0` — but since 1.0.10
    // every source anime id is NEGATIVE (SourceIds: filmjoo
    // -(1_000_000+mediaId), bolbol -(2_000_000+postId), animex -id),
    // so the guard was always true and NOTHING was ever saved — the
    // watch-history bug. Only 0 means "no anime" (the field's initial
    // value); a negative id is a real anime.
    if (animeId == 0 || !::exoPlayer.isInitialized) return null
    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
    val dur = exoPlayer.duration.coerceAtLeast(0L)
    if (pos <= 0L) return null
    val savePos = if (dur > 0 && pos >= dur - 5_000) 0L else pos
    return ContinueWatchingProgress(
      animeId = animeId,
      animeTitle = animeTitle,
      coverImageUrl = coverImageUrl,
      episodeNumber = episodeNumber,
      episodeTitle = episodeTitle,
      positionMs = savePos,
      durationMs = dur,
      lastAudioType = audioType,
      lastSourceName = sourceName.ifBlank { null },
    )
  }

  private fun persistContinueWatchingProgress() {
    val progress = buildProgressToPersist() ?: return
    persistenceScope.launch { libraryRepository.saveWatchProgress(progress) }
  }

  /**
   * Per-episode progress for the details screen ("ادامه پخش + X٪" / "دیده شده"
   * and "up to which episode was last watched"). Called from the same points
   * as [persistContinueWatchingProgress]: the 5s save loop and onDestroy
   * (via [persistEpisodeProgressSync]).
   *
   * NOTE: the position saved here is the player's real current position, NOT
   * [ContinueWatchingProgress.positionMs] from [buildProgressToPersist]:
   * that helper zeroes the position within 5s of the end (a continue-watching
   * resume rule, so playback never resumes at the very end). Reusing the
   * zeroed value here would upsert positionMs = 0 over the >= 90% row at
   * the end of an episode and erase the "watched" state. The duration and
   * the nothing-to-save guard still come from [buildProgressToPersist].
   * Unknown season is stored as 0 (the same convention as
   * episodeProgressKey in DetailsModels).
   */
  private fun persistEpisodeProgress() {
    val progress = buildProgressToPersist() ?: return
    val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
    persistenceScope.launch {
      libraryRepository.saveEpisodeProgress(
        EpisodeProgress(
          animeId = animeId,
          seasonNumber = seasonNumber ?: 0,
          episodeNumber = episodeNumber,
          positionMs = positionMs,
          durationMs = progress.durationMs,
        )
      )
    }
  }

  /** Synchronous last write used from onDestroy, before the scope is cancelled. */
  private fun persistContinueWatchingProgressSync() {
    val progress = buildProgressToPersist() ?: return
    runBlocking { libraryRepository.saveWatchProgress(progress) }
  }

  /** Synchronous per-episode last write used from onDestroy. */
  private fun persistEpisodeProgressSync() {
    val progress = buildProgressToPersist() ?: return
    val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
    runBlocking {
      libraryRepository.saveEpisodeProgress(
        EpisodeProgress(
          animeId = animeId,
          seasonNumber = seasonNumber ?: 0,
          episodeNumber = episodeNumber,
          positionMs = positionMs,
          durationMs = progress.durationMs,
        )
      )
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    // M-P15: rotation / recreation restores exactly where playback was.
    if (::exoPlayer.isInitialized) {
      outState.putLong(KEY_SAVED_POSITION_MS, exoPlayer.currentPosition.coerceAtLeast(0L))
    }
    outState.putInt(KEY_SAVED_EPISODE_NUMBER, episodeNumber)
    outState.putString(KEY_SAVED_EPISODE_TITLE, episodeTitle)
    outState.putInt(KEY_SAVED_QUALITY_INDEX, selectedQualityIndexState)
    outState.putBoolean(KEY_SAVED_LOCKED, isLockedState)
  }

  override fun onPause() {
    super.onPause()
    // fix229: the up-next countdown must not start the next
    // episode while the app is in the background.
    dismissUpNext()
    persistContinueWatchingProgress()
    persistEpisodeProgress()
    if (::exoPlayer.isInitialized) {
      exoPlayer.pause()
    }
  }

  override fun onStop() {
    super.onStop()
    persistContinueWatchingProgress()
  }

  override fun onDestroy() {
    upNextCountdownJob?.cancel()
    resolveNextJob?.cancel()
    sourceFallbackJob?.cancel()
    bufferingWatchdogJob?.cancel()
    skipTimesJob?.cancel()
    // M-P7: the last progress write runs synchronously, then the scope is cancelled
    // so no coroutine outlives the activity.
    persistContinueWatchingProgressSync()
    persistEpisodeProgressSync()
    persistenceScope.cancel()
    if (::exoPlayer.isInitialized) {
      exoPlayer.release()
    }
    super.onDestroy()
  }

  companion object {
    // 1.0.4: continuous BUFFERING longer than this trips the watchdog.
    // 1.0.8: raised 12s -> 30s. On slow networks (Iran + VPN) even a tiny
    // base-URL response measured 12s in the connection test, so a 12s
    // watchdog killed streams that were merely slow, not dead.
    private const val BUFFERING_WATCHDOG_TIMEOUT_MS = 30_000L

    // fix194: shorter leash for fallback links at the start of
    // playback, after the first quality already stalled or errored
    // (see bufferingWatchdogTimeoutMs).
    private const val FALLBACK_BUFFERING_WATCHDOG_TIMEOUT_MS = 15_000L

    // fix258: how often the progress watchdog samples the buffered
    private const val BUFFERING_WATCHDOG_POLL_MS = 5_000L
    private const val SAME_QUALITY_MAX_RETRIES = 2

    // fix194: hard cap for one source-level re-resolve chain (fresh
    // same-source resolve, then other sources). Past it the error card
    // shows instead of an endless loading spinner.
    private const val SOURCE_FALLBACK_TIMEOUT_MS = 60_000L

    private const val EXTRA_ANIME_ID = "extra_anime_id"
    private const val EXTRA_ANIME_TITLE = "extra_anime_title"
    private const val EXTRA_COVER_IMAGE_URL = "extra_cover_image_url"
    private const val EXTRA_EPISODE_NUMBER = "extra_episode_number"
    private const val EXTRA_SEASON_NUMBER = "extra_season_number"
    private const val EXTRA_EPISODE_TITLE = "extra_episode_title"
    private const val EXTRA_AUDIO_TYPE = "extra_audio_type"
    private const val EXTRA_SOURCE_NAME = "extra_source_name"
    // 1.0.55: the exact source enum name (see sourceFromId).
    private const val EXTRA_SOURCE_ID = "extra_source_id"
    private const val EXTRA_INITIAL_POSITION_MS = "extra_initial_position_ms"
    private const val EXTRA_SELECTED_QUALITY_INDEX = "extra_selected_quality_index"
    private const val EXTRA_PREFERRED_QUALITY = "extra_preferred_quality"
    private const val EXTRA_AUTO_PLAY_NEXT = "extra_auto_play_next"
    private const val EXTRA_ENABLE_SUBTITLES = "extra_enable_subtitles"
    private const val EXTRA_DATA_SAVER = "extra_data_saver"
    private const val EXTRA_EPISODE_NUMBERS = "extra_episode_numbers"
    private const val EXTRA_EPISODE_TITLES = "extra_episode_titles"
    private const val EXTRA_QUALITY_URLS = "extra_quality_urls"
    private const val EXTRA_QUALITY_LABELS = "extra_quality_labels"
    private const val EXTRA_QUALITY_REFERERS = "extra_quality_referers"
    private const val EXTRA_QUALITY_USER_AGENTS = "extra_quality_user_agents"
    // 1.0.10 (#10): subtitle URL per quality, parallel to the lists above.
    private const val EXTRA_QUALITY_SUBTITLE_URLS = "extra_quality_subtitle_urls"
    private const val KEY_SAVED_POSITION_MS = "saved_position_ms"
    private const val KEY_SAVED_EPISODE_NUMBER = "saved_episode_number"
    private const val KEY_SAVED_EPISODE_TITLE = "saved_episode_title"
    private const val KEY_SAVED_QUALITY_INDEX = "saved_quality_index"
    private const val KEY_SAVED_LOCKED = "saved_locked"

    fun createIntent(
      context: Context,
      animeId: Int,
      animeTitle: String,
      coverImageUrl: String?,
      episodeNumber: Int,
      episodeTitle: String,
      seasonNumber: Int? = null,
      audioType: StreamAudioType,
      sourceName: String,
      // 1.0.55: the exact source the caller resolved (StreamingSource
      // enum name, "" when unknown) — the persianName alone cannot
      // identify an adult source.
      sourceId: String = "",
      initialPositionMs: Long,
      qualityOptions: List<PlayerQualityOption>,
      selectedQualityIndex: Int = -1,
      preferredQualityLabel: String = "720p",
      autoPlayNextEpisode: Boolean = true,
      enableSubtitlesByDefault: Boolean = true,
      dataSaverEnabled: Boolean = false,
      episodeNumbers: IntArray = intArrayOf(),
      episodeTitles: ArrayList<String> = arrayListOf(),
    ): Intent =
      Intent(context, PlayerActivity::class.java).apply {
        putExtra(EXTRA_ANIME_ID, animeId)
        putExtra(EXTRA_ANIME_TITLE, animeTitle)
        putExtra(EXTRA_COVER_IMAGE_URL, coverImageUrl)
        putExtra(EXTRA_EPISODE_NUMBER, episodeNumber)
        putExtra(EXTRA_EPISODE_TITLE, episodeTitle)
        putExtra(EXTRA_SEASON_NUMBER, seasonNumber ?: -1)
        putExtra(EXTRA_AUDIO_TYPE, audioType.name)
        putExtra(EXTRA_SOURCE_NAME, sourceName)
        putExtra(EXTRA_SOURCE_ID, sourceId)
        putExtra(EXTRA_INITIAL_POSITION_MS, initialPositionMs)
        putExtra(EXTRA_SELECTED_QUALITY_INDEX, selectedQualityIndex)
        putExtra(EXTRA_PREFERRED_QUALITY, preferredQualityLabel)
        putExtra(EXTRA_AUTO_PLAY_NEXT, autoPlayNextEpisode)
        putExtra(EXTRA_ENABLE_SUBTITLES, enableSubtitlesByDefault)
        putExtra(EXTRA_DATA_SAVER, dataSaverEnabled)
        putExtra(EXTRA_EPISODE_NUMBERS, episodeNumbers)
        putStringArrayListExtra(EXTRA_EPISODE_TITLES, episodeTitles)
        putStringArrayListExtra(EXTRA_QUALITY_URLS, ArrayList(qualityOptions.map { it.url }))
        putStringArrayListExtra(
          EXTRA_QUALITY_LABELS,
          ArrayList(qualityOptions.map { it.qualityLabel }),
        )
        putStringArrayListExtra(EXTRA_QUALITY_REFERERS, ArrayList(qualityOptions.map { it.referer }))
        putStringArrayListExtra(
          EXTRA_QUALITY_USER_AGENTS,
          ArrayList(qualityOptions.map { it.userAgent }),
        )
        // 1.0.10 (#10): subtitle URLs ride with the quality list so the
        // external player can send them (see extractArgs).
        putStringArrayListExtra(
          EXTRA_QUALITY_SUBTITLE_URLS,
          ArrayList(qualityOptions.map { it.subtitleUrl.orEmpty() }),
        )
      }
  }
}
