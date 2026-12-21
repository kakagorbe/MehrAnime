@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.navigation

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.R
import com.example.data.local.SettingsDataStoreRepository
import com.example.data.local.db.MehrAnimeDatabase
import com.example.data.remote.common.AdultProxyBackup
import com.example.data.remote.common.AdultWorkerManager
import com.example.data.remote.common.ConnectivityProbe
import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.VpnDetector
import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.adult.AnimationApiClient
import com.example.data.remote.adult.HanimeApiClient
import com.example.data.remote.adult.HanimeWebSigner
import com.example.data.remote.adult.HStreamApiClient
import com.example.data.remote.adult.HentaiMamaApiClient
import com.example.data.remote.adult.HentaiPlayApiClient
import com.example.data.remote.adult.HentaigasmApiClient
import com.example.data.remote.adult.OppaiStreamApiClient
import com.example.data.remote.adult.SexVideoApiClient
import com.example.data.remote.adult.WatchHentaiApiClient
import com.example.data.remote.common.SourceHostRegistry
import com.example.data.remote.streaming.AniVaultApiClient
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.BolbolJanClient
import com.example.data.remote.streaming.FilmjooApiClient
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamingFallbackResolver
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.comic.ComicClients
import com.example.data.repository.AnimeRepositoryImpl
import com.example.data.repository.ComicDownloadRepositoryImpl
import com.example.data.repository.ComicRepositoryImpl
import com.example.data.repository.DownloadRepositoryImpl
import com.example.data.repository.LibraryRepositoryImpl
import com.example.domain.model.Anime
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ComicSummary
import com.example.domain.model.UserSettings
import com.example.ui.assistant.AssistantDestination
import com.example.ui.assistant.AssistantFab
import com.example.ui.assistant.AssistantScreen
import com.example.ui.assistant.AssistantViewModel
import com.example.ui.browse.BrowseScreen
import com.example.ui.comic.ComicBrowseViewModel
import com.example.ui.comic.ComicDetailsScreen
import com.example.ui.comic.ComicDetailsViewModel
import com.example.ui.comic.ComicListScreen
import com.example.ui.comic.ComicReaderScreen
import com.example.ui.comic.ComicReaderViewModel
import com.example.ui.browse.BrowseViewModel
import com.example.ui.components.MehrAnimeLogo
import com.example.ui.components.MehrAnimeLogoSize
import com.example.ui.components.MehrBottomNavBar
import com.example.ui.details.DetailsScreen
import com.example.ui.details.DetailsViewModel
import com.example.ui.downloads.DownloadsScreen
import com.example.ui.downloads.DownloadsViewModel
import com.example.ui.home.HomeScreen
import com.example.ui.home.HomeViewModel
import com.example.ui.library.LibraryScreen
import com.example.ui.library.LibraryViewModel
import com.example.ui.search.AdultSearchScreen
import com.example.ui.search.AdultSearchViewModel
import com.example.ui.search.SearchHistoryDataStore
import com.example.ui.search.SearchScreen
import com.example.ui.search.SearchViewModel
import com.example.ui.section.SectionScreen
import com.example.ui.section.SectionViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.update.AppUpdateBubble
import com.example.ui.update.AppUpdateManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.LocalGlassHazeState
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.ThemeScreenOverlays
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

// fix252: one clicked card's seed for the details page —
// main title/poster plus the alternate titles/posters the
// card already proved (poster fallback + identity proof).
private data class DetailsCardSeed(
  val title: String,
  val posterUrl: String?,
  val posterAlternates: List<String> = emptyList(),
  val titleAlternates: List<String> = emptyList(),
)

@Composable
fun MainShell(
  settings: UserSettings,
  onSelectTheme: (AppThemeMode) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val appContext = context.applicationContext

  val splashTransitionState = remember { MutableTransitionState(false) }
  var splashFinished by rememberSaveable { mutableStateOf(false) }
  // fix249: intro sample 1 - red manga wave first, then the app name
  // is written at a readable pace (clip reveal keeps Persian letter
  // joining); the whole intro is ~1.7s. A tap skips
  // it immediately; content underneath is composed from the start.
  val splashProgress = remember { Animatable(0f) }
  LaunchedEffect(splashFinished) {
    if (!splashFinished) {
      splashTransitionState.targetState = true
      splashProgress.animateTo(
        targetValue = 1f,
        animationSpec = tween(durationMillis = 1400, easing = LinearEasing),
      )
      splashTransitionState.targetState = false
      delay(300L)
      splashFinished = true
    }
  }

  // Adult traffic via Worker: on entry, refresh the worker list
  // (cached list + random pick already applied in MehrAnimeApp) and
  // run the IP-country check — a non-Iranian IP (VPN on) turns the
  // worker off and adult traffic goes direct through the VPN.
  LaunchedEffect(Unit) {
    launch { VpnDetector.refreshIfStale() }
    launch { AdultWorkerManager.refreshList() }
  }

  // Private-proxy backup (four Cloudflare-blocked sources only):
  // push the saved address; the selector reads it per request.
  LaunchedEffect(settings.adultProxyAddress) {
    AdultProxyBackup.updateAddress(settings.adultProxyAddress)
  }

  // 1.0.43: a network change (VPN on/off, WiFi/mobile switch) only
  // invalidates the cached IP-country answer — no network call here.
  // The next Adults entry re-checks and flips the bypass if the
  // country changed.
  DisposableEffect(Unit) {
    val connectivityManager =
      appContext.getSystemService(ConnectivityManager::class.java)
    val callback =
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          VpnDetector.invalidate()
        }

        override fun onLost(network: Network) {
          VpnDetector.invalidate()
        }
      }
    runCatching {
      connectivityManager?.registerNetworkCallback(
        NetworkRequest.Builder().build(),
        callback,
      )
    }
    onDispose {
      runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }
  }

  val database = remember(appContext) { MehrAnimeDatabase.getInstance(appContext) }
  val settingsRepository = remember(appContext) { SettingsDataStoreRepository(appContext) }
  // 1.0.17: adults-section password store. Its own remember (not inside
  // the repository block below) so the HomeViewModel.Factory call site
  // can reach it — the repository block's locals are not visible there.
  // 1.0.21: the store holds no state any more (one fixed password,
  // hash-only verification), so it takes no context.
  // fix257: appContext only feeds the failed-attempt
  // counter/cooldown prefs inside the store.
  val adultPasswordStore = remember { AdultPasswordStore(appContext) }
  val animeRepository =
    remember(appContext, database) {
      // 1.0.14: host rotation needs the application context once so the
      // last-good host per source survives restarts (12 h TTL). Until
      // this runs, the rotators work memory-only.
      SourceHostRegistry.init(appContext)
      // 1.0.10: AniList is gone — the repository is built from the
      // streaming sources only (DESIGN.md §2/§5). One shared streaming
      // client; no AniList client, service or offline cache any more.
      val streamingOkHttp = NetworkModule.provideStreamingOkHttpClient()
      val streamingCacheDir = java.io.File(appContext.cacheDir, "streaming")
      // 1.0.10 (#6): a SINGLE BolbolJanClient instance, shared by the
      // repository (search/details) and the resolver (episode resolve)
      // — two instances used to race writing the same 28 MB index file.
      val bolbolJanClient = BolbolJanClient(streamingOkHttp, streamingCacheDir)
      // 1.0.17: adults section clients (same shared streaming client).
      val hanimeApiClient = HanimeApiClient(streamingOkHttp, streamingCacheDir)
      val watchHentaiApiClient = WatchHentaiApiClient(streamingOkHttp)
      val hanimeSigner = HanimeWebSigner(appContext)
      // 1.0.25: adult fallbacks after WatchHentai (same shared client).
      val hentaiMamaApiClient = HentaiMamaApiClient(streamingOkHttp)
      val hStreamApiClient = HStreamApiClient(streamingOkHttp)
      // 1.0.56: Oppai.stream, last hentai fallback (same shared client).
      val oppaiStreamApiClient = OppaiStreamApiClient(streamingOkHttp)
      // 1.0.57: Hentaigasm, before Oppai in the chain (same shared client).
      val hentaigasmApiClient = HentaigasmApiClient(streamingOkHttp)
      // 1.0.58: HentaiPlay, after Hentaigasm and before Oppai in the
      // chain (same shared client).
      val hentaiPlayApiClient = HentaiPlayApiClient(streamingOkHttp)
      // 1.0.35: sex-video sources (same shared client; the cache dir
      // backs the sex-video registry in the resolver, not the client).
      val sexVideoApiClient = SexVideoApiClient(streamingOkHttp)
      // 1.0.83: animation sources share the adult clients above.
      val animationApiClient =
        AnimationApiClient(
          okHttpClient = streamingOkHttp,
          sexVideo = sexVideoApiClient,
          hentaigasm = hentaigasmApiClient,
          watchHentai = watchHentaiApiClient,
          hentaiMama = hentaiMamaApiClient,
          vocabularyCacheDir =
            File(appContext.filesDir, "animation-vocabulary"),
        )
      AnimeRepositoryImpl(
        titleMappingDao = database.titleMappingDao(),
        watchlistDao = database.watchlistDao(),
        continueWatchingDao = database.continueWatchingDao(),
        streamingFallbackResolver =
          StreamingFallbackResolver(
            StreamingFallbackResolver.defaultProviders(
              streamingOkHttp,
              streamingCacheDir,
              bolbolJanClient = bolbolJanClient,
            ),
            // 1.0.10 (#1): the playback-source toggles really work now —
            // source 1 = FILMJOO, source 2 = BOLBOL_JAN, source 3 =
            // ANIMEX, source 4 = ANIVAULT (1.0.25; toggle numbering is
            // the toggle order, not the priority — AniVault's priority
            // is 6, priorities 4/5 are the adult sources, which have
            // no toggles). The mapping is defined once, in the resolver.
            // Read live from DataStore on every probe, so a toggle flip
            // applies to the next resolve without restarting the app.
            // NOTE: DESIGN.md §5 names this `observeSettings()` — no
            // such API exists; the repository exposes `settingsFlow`
            // (see SettingsRepository), so the lambda reads its first
            // value.
            enabledSources = {
              val s = settingsRepository.settingsFlow.first()
              buildSet {
                if (s.playbackSource1Enabled) add(StreamingSource.FILMJOO)
                if (s.playbackSource2Enabled) add(StreamingSource.BOLBOL_JAN)
                if (s.playbackSource3Enabled) add(StreamingSource.ANIMEX)
                if (s.playbackSource4Enabled) add(StreamingSource.ANIVAULT)
              }
            },
          ),
        brokenLinkReportDao = database.brokenLinkReportDao(),
        // 1.0.3: Persian search fallback — Filmjoo knows Persian titles.
        filmjooApiClient = FilmjooApiClient(streamingOkHttp),
        // 1.0.5 (group F): multi-source search — Animex + Bolbol Jan join
        // Filmjoo. Same streaming client, same cache dir as the
        // resolver's Bolbol client (the 28 MB index is shared, not
        // downloaded twice) — it is the SAME instance now (see above).
        animexApiClient = AnimexApiClient(streamingOkHttp),
        bolbolJanClient = bolbolJanClient,
        // fix213: AniVault joins the details-page episode union
        // (proven-episode probe). Its cold watch call can take
        // ~44 s, so it gets its own long call timeout, exactly
        // like the playback provider's client.
        aniVaultApiClient =
          AniVaultApiClient(
            streamingOkHttp.newBuilder()
              .callTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
              .build()
          ),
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
    }
  val libraryRepository =
    remember(database) {
      LibraryRepositoryImpl(
        watchlistDao = database.watchlistDao(),
        continueWatchingDao = database.continueWatchingDao(),
        titleMappingDao = database.titleMappingDao(),
        episodeProgressDao = database.episodeProgressDao(),
      )
    }
  val downloadRepository =
    remember(appContext, database, animeRepository) {
      DownloadRepositoryImpl(
        appContext = appContext,
        downloadDao = database.downloadDao(),
        // fix267: fresh-link re-resolve on FAILED resume.
        animeRepository = animeRepository,
      )
    }

  // 1.0.71: comics repository — comic clients on the shared
  // streaming client (worker interceptor routes them), progress
  // in its own Room tables. A later source is one more client in
  // this list (1.0.72 added e-hentai, 3hentai, hentaifox and
  // mangadistrict; 1.0.73 added doujins and the four mirrors;
  // 1.0.74 adds multporn, hentairead and 3hentai.to — fourteen
  // sources; the paheal booru was probed and dropped because
  // its no-content-tags policy defeats the tag blacklist).
  // List order is merge priority: title-dedupe keeps the first
  // copy, so the originals rank above the mirrors.
  val comicRepository =
    remember(appContext, database) {
      val comicOkHttp = NetworkModule.provideStreamingOkHttpClient()
      ComicRepositoryImpl(
        // fix220: the client list lives in ComicClients so the
        // download worker resolves chapters from exactly the
        // same fifteen sources, in the same merge order.
        clients = ComicClients.create(comicOkHttp),
        continueReadingDao = database.comicContinueReadingDao(),
        chapterProgressDao = database.comicChapterProgressDao(),
        vocabularyCacheDir =
          java.io.File(appContext.filesDir, "comic-vocabulary"),
        // fix220: downloaded chapters open offline from disk.
        comicDownloadDao = database.comicDownloadDao(),
        filesDir = appContext.filesDir,
      )
    }

  // fix220: comic chapter downloads — own table, own queue,
  // page files in private storage (filesDir/comic-downloads).
  val comicDownloadRepository =
    remember(appContext, database) {
      ComicDownloadRepositoryImpl(
        appContext = appContext,
        downloadDao = database.comicDownloadDao(),
      )
    }

  // 1.0.10: the Browse genre chips need the live Animex genre list —
  // a shared client on the streaming client (same family as the
  // repository's clients). Without it Browse keeps the static list.
  val browseAnimexApiClient = remember(appContext) {
    AnimexApiClient(NetworkModule.provideStreamingOkHttpClient())
  }

  // fix246: light background self-update check, once per launch.
  LaunchedEffect(Unit) { AppUpdateManager.check(appContext) }
  val appUpdateState by AppUpdateManager.state.collectAsStateWithLifecycle()
  var appUpdateBubbleDismissed by rememberSaveable { mutableStateOf(false) }

  val navController = rememberNavController()
  val navBackStackEntry by navController.currentBackStackEntryAsState()
  val currentRoute = navBackStackEntry?.destination?.route

  fun navigateToTab(route: String) {
    navController.navigate(route) {
      popUpTo(navController.graph.findStartDestination().id) {
        saveState = true
      }
      launchSingleTop = true
      restoreState = true
    }
  }

  // fix229/fix252: last clicked card's seed per id, so the
  // details page opens with the known title at once AND keeps
  // the card's alternate posters/titles for the poster
  // fallback chain and the identity proof. A poorer path
  // (continue-watching, history, related) merges into the
  // richer seed already known for the same id instead of
  // overwriting it with less.
  val detailsSeeds =
    remember { mutableStateMapOf<Int, DetailsCardSeed>() }
  // fix252: same for comics — the clicked card itself seeds
  // the comic details page (title + cover + cover fallbacks).
  val comicSeeds =
    remember { mutableStateMapOf<String, ComicSummary>() }

  fun openDetails(
    animeId: Int,
    sharedKey: String,
    seedTitle: String? = null,
    seedPosterUrl: String? = null,
    seedPosterAlternates: List<String> = emptyList(),
    seedTitleAlternates: List<String> = emptyList(),
  ) {
    val title =
      seedTitle?.takeIf { it.isNotBlank() }
        ?: seedTitleAlternates.firstOrNull { it.isNotBlank() }
    if (title != null) {
      val previous = detailsSeeds[animeId]
      detailsSeeds[animeId] =
        DetailsCardSeed(
          title = title,
          posterUrl =
            seedPosterUrl?.takeIf { it.isNotBlank() }
              ?: previous?.posterUrl,
          posterAlternates =
            (
              seedPosterAlternates +
                listOfNotNull(previous?.posterUrl) +
                (previous?.posterAlternates ?: emptyList())
              )
              .map { it.trim() }
              .filter { it.isNotEmpty() && it != seedPosterUrl }
              .distinct()
              .take(12),
          titleAlternates =
            (
              seedTitleAlternates +
                listOfNotNull(previous?.title) +
                (previous?.titleAlternates ?: emptyList())
              )
              .map { it.trim() }
              .filter { it.isNotEmpty() && it != title }
              .distinct()
              .take(16),
        )
    }
    navController.navigate(MehrRoutes.detailsRoute(animeId, sharedKey)) {
      launchSingleTop = true
    }
  }

  // fix252: every card-object click (home, browse, search,
  // adults search, section see-all — anime, hentai, sex-video
  // and animation alike) carries the WHOLE card seed: main
  // title/poster plus every alternate title/poster the card
  // already proved, instead of dropping them at the tap.
  fun openCardDetails(anime: Anime, sharedKey: String) {
    openDetails(
      anime.id,
      sharedKey,
      anime.displayTitle,
      anime.coverImageUrl,
      seedPosterAlternates =
        anime.posterAlternates +
          listOfNotNull(anime.bannerImageUrl),
      seedTitleAlternates = anime.titleCandidates,
    )
  }

  // fix227: comic details/reader are adult content — every entry
  // (home, search, library, downloads, assistant) re-checks the
  // gate live; a locked session goes to the gated adult search.
  fun openComicDetails(
    comicId: String,
    seed: ComicSummary? = null,
  ) {
    // fix252: remember the clicked comic card as the details
    // seed; a seedless path keeps the richer seed already
    // known for the same comic, and cover fallbacks union.
    if (seed != null) {
      val previous = comicSeeds[comicId]
      comicSeeds[comicId] =
        if (previous == null) {
          seed
        } else {
          seed.copy(
            coverFallbackUrls =
              (
                seed.coverFallbackUrls +
                  listOfNotNull(previous.coverUrl) +
                  previous.coverFallbackUrls
                )
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != seed.coverUrl }
                .distinct()
                .take(12),
          )
        }
    }
    if (!adultPasswordStore.isUnlockedThisSession) {
      navController.navigate(MehrRoutes.ADULT_SEARCH) {
        launchSingleTop = true
      }
      return
    }
    navController.navigate(MehrRoutes.comicDetailsRoute(comicId)) {
      launchSingleTop = true
    }
  }

  fun openComicReader(comicId: String, chapterId: String, page: Int) {
    if (!adultPasswordStore.isUnlockedThisSession) {
      navController.navigate(MehrRoutes.ADULT_SEARCH) {
        launchSingleTop = true
      }
      return
    }
    navController.navigate(MehrRoutes.comicReaderRoute(comicId, chapterId, page)) {
      launchSingleTop = true
    }
  }

  fun openComicList() {
    if (!adultPasswordStore.isUnlockedThisSession) {
      navController.navigate(MehrRoutes.ADULT_SEARCH) {
        launchSingleTop = true
      }
      return
    }
    navController.navigate(MehrRoutes.COMIC_LIST) {
      launchSingleTop = true
    }
  }

  val showBottomBar =
    currentRoute != MehrRoutes.ASSISTANT &&
      currentRoute?.startsWith(MehrRoutes.SEARCH_BASE) != true &&
      currentRoute?.startsWith(MehrRoutes.SECTION_BASE) != true &&
      currentRoute?.startsWith("details/") != true &&
      currentRoute?.startsWith("comic/") != true

  val mehrColors = LocalMehrColors.current
  val primaryAmbient = mehrColors.heroAmbientPrimary
  val secondaryAmbient = mehrColors.heroAmbientSecondary
  val effectiveQualityLabel =
    if (settings.dataSaverEnabled) "480p" else settings.defaultQuality.label

  // 1.0.20 (Glass — true blur): one Haze state for the whole shell. The
  // source is the NavHost content (the screens); the effects are the
  // floating pill nav + the glass cards inside the screens. In any other
  // theme the state stays unprovided (null) and every glass modifier is
  // a no-op. Creating the HazeState is cheap (no layers until used).
  // 1.0.20b: Haze 1.5.4 ships no remember-creator for the state —
  // HazeState is a plain @Stable class with a public constructor
  // (verified against the 1.5.4 sources jar from Maven Central),
  // so remember { } it directly.
  val isGlassTheme = settings.themeMode == AppThemeMode.GLASS_LIGHT
  val glassHazeState = remember { HazeState() }

  Box(modifier = modifier.fillMaxSize()) {
    CompositionLocalProvider(
      LocalGlassHazeState provides if (isGlassTheme) glassHazeState else null
    ) {
    Scaffold(
      modifier =
        Modifier.fillMaxSize().drawBehind {
          drawRect(
            brush =
              Brush.radialGradient(
                colors = listOf(primaryAmbient, Color.Transparent),
                center = Offset(size.width * 0.82f, size.height * 0.08f),
                radius = size.maxDimension * 0.65f,
              )
          )
          drawRect(
            brush =
              Brush.radialGradient(
                colors = listOf(secondaryAmbient, Color.Transparent),
                center = Offset(size.width * 0.14f, size.height * 0.68f),
                radius = size.maxDimension * 0.55f,
              )
          )
        },
      containerColor = Color.Transparent,
      contentWindowInsets = WindowInsets.statusBars,
      bottomBar = {
        if (showBottomBar) {
          MehrBottomNavBar(
            currentRoute = currentRoute,
            onNavigate = { destination ->
              val targetRoute =
                if (destination == MehrTopLevelDestination.LIBRARY) {
                  MehrRoutes.libraryRoute(LibraryTab.WATCHLIST)
                } else {
                  destination.route
                }
              navigateToTab(targetRoute)
            },
          )
        }
      },
    ) { innerPadding ->
      // 1.0.20 (Glass): the content runs under the floating pill nav
      // (no bottom padding) so the nav actually has scrolling content
      // behind it to blur, and the whole NavHost is the Haze source for
      // the nav + the glass cards. In other themes the padding is
      // exactly as before.
      // 1.0.37 (crash fix): SharedTransitionLayout removed — it was the
      // only LookaheadScope in the app, and with lazy lists inside it
      // Compose UI 1.7.2 crashes with "Placement happened before
      // lookahead" (Google issue 336140982) on plain scrolling. The
      // NavHost takes the wrapper's modifiers directly; the fade
      // enter/exit transitions are unchanged.
      NavHost(
        navController = navController,
        startDestination = MehrRoutes.HOME,
        modifier =
          Modifier.fillMaxSize()
            .padding(
              top = innerPadding.calculateTopPadding(),
              bottom =
                if (isGlassTheme) 0.dp else innerPadding.calculateBottomPadding(),
            )
            .then(
              if (isGlassTheme) Modifier.hazeSource(state = glassHazeState)
              else Modifier
            ),
        enterTransition = { fadeIn(animationSpec = tween(260)) },
          exitTransition = { fadeOut(animationSpec = tween(220)) },
          popEnterTransition = { EnterTransition.None },
          popExitTransition = { ExitTransition.None },
        ) {
          composable(MehrRoutes.HOME) {
            val homeViewModel: HomeViewModel =
              viewModel(
                factory =
                  HomeViewModel.Factory(
                    animeRepository,
                    libraryRepository,
                    // 1.0.9: the real device-online check, so the empty-home
                    // error never claims "no internet" when the device is
                    // online and only the info server is unreachable.
                    isDeviceOnline = { ConnectivityProbe.isDeviceOnline(appContext) },
                    adultPasswordStore = adultPasswordStore,
                    comicRepository = comicRepository,
                  )
              )
            HomeScreen(
              viewModel = homeViewModel,
              onNavigateToSearch = { preset, genre, genreLabel ->
                navController.navigate(MehrRoutes.searchRoute(preset, genre, genreLabel)) {
                  launchSingleTop = true
                }
              },
              onNavigateToSection = { kind, genre ->
                navController.navigate(MehrRoutes.sectionRoute(kind, genre)) {
                  launchSingleTop = true
                }
              },
              onNavigateToHistory = {
                navigateToTab(MehrRoutes.libraryRoute(LibraryTab.HISTORY))
              },
              onNavigateToSettings = { navigateToTab(MehrRoutes.SETTINGS) },
              onOpenAnimeDetails = { anime, sharedKey ->
                openCardDetails(anime, sharedKey)
              },
              onPlayAnime = { anime, sharedKey ->
                openCardDetails(anime, sharedKey)
              },
              onResumeWatching = { progress ->
                // fix230: continue-watching seed.
                openDetails(
                  progress.animeId,
                  "continue_poster_${progress.animeId}",
                  progress.animeTitle,
                  progress.coverImageUrl,
                )
              },
              onOpenComicsSection = { openComicList() },
              onOpenComicDetails = { comic -> openComicDetails(comic.id, comic) },
              animatedVisibilityScope = this@composable,
            )
          }
          composable(MehrRoutes.ANIME) {
            val browseViewModel: BrowseViewModel =
              viewModel(
                factory =
                  BrowseViewModel.Factory(
                    animeRepository,
                    animexApiClient = browseAnimexApiClient,
                  )
              )
            BrowseScreen(
              viewModel = browseViewModel,
              onNavigateToSearch = {
                navController.navigate(MehrRoutes.searchRoute()) { launchSingleTop = true }
              },
              onOpenAnimeDetails = { anime, sharedKey ->
                openCardDetails(anime, sharedKey)
              },
              animatedVisibilityScope = this@composable,
            )
          }
          composable(
            route = MehrRoutes.SEARCH,
            arguments =
              listOf(
                navArgument(MehrRoutes.SEARCH_ARG_PRESET) {
                  type = NavType.StringType
                  defaultValue = SearchPreset.TRENDING.name
                },
                navArgument(MehrRoutes.SEARCH_ARG_GENRE) {
                  type = NavType.StringType
                  defaultValue = ""
                },
                navArgument(MehrRoutes.SEARCH_ARG_GENRE_LABEL) {
                  type = NavType.StringType
                  defaultValue = ""
                },
              ),
          ) { backStackEntry ->
            val presetName =
              backStackEntry.arguments?.getString(MehrRoutes.SEARCH_ARG_PRESET).orEmpty()
            val preset =
              runCatching { SearchPreset.valueOf(presetName) }.getOrDefault(SearchPreset.TRENDING)
            val genre = backStackEntry.arguments?.getString(MehrRoutes.SEARCH_ARG_GENRE).orEmpty()
            val genreLabel =
              backStackEntry.arguments?.getString(MehrRoutes.SEARCH_ARG_GENRE_LABEL).orEmpty()

            val searchViewModel: SearchViewModel =
              viewModel(
                key = "search_vm_${preset.name}_$genre",
                factory =
                  SearchViewModel.Factory(
                    animeRepository = animeRepository,
                    libraryRepository = libraryRepository,
                    initialPreset = preset,
                    initialGenre = genre,
                    initialGenreLabel = genreLabel,
                    // 1.0.5 (group F): persistent search history. Without
                    // this the history is session-only (in-memory store).
                    searchHistoryStore = SearchHistoryDataStore(appContext),
                    // 1.0.23: the shared Animex client for the filter
                    // sheet (live genre + country lists, WP country
                    // branch). Same instance Browse uses.
                    animexApiClient = browseAnimexApiClient,
                  ),
              )
            SearchScreen(
              viewModel = searchViewModel,
              onBackClick = { navController.popBackStack() },
              onOpenAnimeDetails = { anime, sharedKey ->
                openCardDetails(anime, sharedKey)
              },
              // 1.0.23: the adults search entry → the locked adults
              // search screen (password gate there).
              onOpenAdultSearch = { navController.navigate(MehrRoutes.ADULT_SEARCH) },
              animatedVisibilityScope = this@composable,
            )
          }
          composable(route = MehrRoutes.ADULT_SEARCH) {
            // 1.0.23: adults search — its own ViewModel with the SAME
            // AdultPasswordStore instance as the home section, so the
            // session unlock is shared: unlocking once unlocks both
            // for the session, closing the app locks both again.
            val adultSearchViewModel: AdultSearchViewModel =
              viewModel(
                key = "adult_search_vm",
                factory =
                  AdultSearchViewModel.Factory(
                    animeRepository = animeRepository,
                    adultPasswordStore = adultPasswordStore,
                  ),
              )
            val comicSearchViewModel: ComicBrowseViewModel =
              viewModel(
                key = "comic_search_vm",
                factory = ComicBrowseViewModel.Factory(comicRepository),
              )
            val context = LocalContext.current
            AdultSearchScreen(
              viewModel = adultSearchViewModel,
              onBackClick = { navController.popBackStack() },
              onOpenAnimeDetails = { anime, sharedKey ->
                openCardDetails(anime, sharedKey)
              },
              comicViewModel = comicSearchViewModel,
              onOpenComicDetails = { comic -> openComicDetails(comic.id, comic) },
              onDontKnowPassword = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Aminnoo99"))
                context.startActivity(intent)
              },
              animatedVisibilityScope = this@composable,
            )
          }
          composable(
            route = MehrRoutes.SECTION,
            arguments =
              listOf(
                navArgument(MehrRoutes.SECTION_ARG_KIND) {
                  type = NavType.StringType
                  defaultValue = SectionKind.TRENDING.name
                },
                navArgument(MehrRoutes.SECTION_ARG_GENRE) {
                  type = NavType.StringType
                  defaultValue = ""
                },
              ),
          ) { backStackEntry ->
            val kindName =
              backStackEntry.arguments?.getString(MehrRoutes.SECTION_ARG_KIND).orEmpty()
            val kind =
              runCatching { SectionKind.valueOf(kindName) }.getOrDefault(SectionKind.TRENDING)
            val genre = backStackEntry.arguments?.getString(MehrRoutes.SECTION_ARG_GENRE).orEmpty()

            // 1.0.26: full section page — its own ViewModel with the
            // SAME AdultPasswordStore instance as the home section and
            // the adults search, so the session unlock is shared:
            // unlocking once unlocks all three for the session,
            // closing the app locks them again.
            // fix228: adult see-all pages get the same gate
            // wrapper as the comic routes — a subscription
            // expiring mid-page re-locks instead of leaving the
            // adult rows on screen. Normal sections are untouched.
            val isAdultsSection =
              kind == SectionKind.ADULTS_TRENDING ||
                kind == SectionKind.ADULTS_NEWEST ||
                kind == SectionKind.SEXVIDEO_TRENDING ||
                kind == SectionKind.SEXVIDEO_NEWEST ||
                kind == SectionKind.SEXVIDEO_TOP_RATED ||
                kind == SectionKind.SEXVIDEO_FULL_VIDEO ||
                kind == SectionKind.SEXVIDEO_BRAZZERS ||
                kind == SectionKind.ANIMATION
            if (isAdultsSection) {
              AdultGateContent(
                adultPasswordStore = adultPasswordStore,
                onOpenGate = {
                  navController.navigate(MehrRoutes.ADULT_SEARCH) {
                    launchSingleTop = true
                  }
                },
              ) {
                // Created inside the gate: nothing adult loads
                // while locked (same as the comic routes).
                val sectionViewModel: SectionViewModel =
                  viewModel(
                    key = "section_vm_${kind.name}_$genre",
                    factory =
                      SectionViewModel.Factory(
                        kind = kind,
                        genre = genre,
                        animeRepository = animeRepository,
                        adultPasswordStore = adultPasswordStore,
                      ),
                  )
                SectionScreen(
                  viewModel = sectionViewModel,
                  onBackClick = { navController.popBackStack() },
                  onOpenAnimeDetails = { anime, sharedKey ->
                    openCardDetails(anime, sharedKey)
                  },
                  onDontKnowPassword = {
                    val intent =
                      Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Aminnoo99"))
                    context.startActivity(intent)
                  },
                  animatedVisibilityScope = this@composable,
                )
              }
            } else {
              val sectionViewModel: SectionViewModel =
                viewModel(
                  key = "section_vm_${kind.name}_$genre",
                  factory =
                    SectionViewModel.Factory(
                      kind = kind,
                      genre = genre,
                      animeRepository = animeRepository,
                      adultPasswordStore = adultPasswordStore,
                    ),
                )
              SectionScreen(
                viewModel = sectionViewModel,
                onBackClick = { navController.popBackStack() },
                // fix230: normal see-all seed (was missing).
                onOpenAnimeDetails = { anime, sharedKey ->
                  openCardDetails(anime, sharedKey)
                },
                onDontKnowPassword = {
                  val intent =
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Aminnoo99"))
                  context.startActivity(intent)
                },
                animatedVisibilityScope = this@composable,
              )
            }
          }
          composable(
            route = MehrRoutes.DETAILS,
            arguments =
              listOf(
                navArgument(MehrRoutes.DETAILS_ARG_ANIME_ID) { type = NavType.IntType },
                navArgument(MehrRoutes.DETAILS_ARG_SHARED_KEY) {
                  type = NavType.StringType
                  defaultValue = ""
                },
              ),
          ) { backStackEntry ->
            val animeId = backStackEntry.arguments?.getInt(MehrRoutes.DETAILS_ARG_ANIME_ID) ?: 0
            val sharedKey =
              backStackEntry.arguments?.getString(MehrRoutes.DETAILS_ARG_SHARED_KEY).orEmpty()
                .ifBlank { "poster_$animeId" }
            // fix228: adult details re-lock on subscription
            // expiry mid-page (same wrapper as the comic
            // routes); normal anime details are untouched.
            val detailsKind = SourceIds.kindOf(animeId)
            val isAdultDetails =
              detailsKind == SourceIds.SourceKind.HANIME ||
                detailsKind == SourceIds.SourceKind.HENTAI_FALLBACK ||
                detailsKind == SourceIds.SourceKind.ANIMATION ||
                detailsKind == SourceIds.SourceKind.SEXVIDEO
            if (isAdultDetails) {
              AdultGateContent(
                adultPasswordStore = adultPasswordStore,
                onOpenGate = {
                  navController.navigate(MehrRoutes.ADULT_SEARCH) {
                    launchSingleTop = true
                  }
                },
              ) {
                // Created inside the gate: nothing adult loads
                // while locked (same as the comic routes).
                val detailsViewModel: DetailsViewModel =
                  viewModel(
                    key = "details_vm_$animeId",
                    factory =
                      DetailsViewModel.Factory(
                        animeId = animeId,
                        animeRepository = animeRepository,
                        libraryRepository = libraryRepository,
                        downloadRepository = downloadRepository,
                        seedTitle = detailsSeeds[animeId]?.title,
                        seedPosterUrl = detailsSeeds[animeId]?.posterUrl,
                        seedPosterAlternates =
                          detailsSeeds[animeId]?.posterAlternates
                            ?: emptyList(),
                        seedTitleAlternates =
                          detailsSeeds[animeId]?.titleAlternates
                            ?: emptyList(),
                      ),
                  )
                DetailsScreen(
                  viewModel = detailsViewModel,
                  sharedKey = sharedKey,
                  animatedVisibilityScope = this@composable,
                  preferredQualityLabel = effectiveQualityLabel,
                  autoPlayNextEpisode = settings.autoPlayNextEpisode,
                  enableSubtitlesByDefault = settings.enableSubtitlesByDefault,
                  dataSaverEnabled = settings.dataSaverEnabled,
                  onBackClick = { navController.popBackStack() },
                  // fix230: related/similar seed.
                  onOpenRelatedAnime = {
                      relatedAnimeId,
                      relatedSharedKey,
                      seedTitle,
                      seedPosterUrl,
                    ->
                    openDetails(
                      relatedAnimeId,
                      relatedSharedKey,
                      seedTitle,
                      seedPosterUrl,
                    )
                  },
                )
              }
            } else {
              val detailsViewModel: DetailsViewModel =
                viewModel(
                  key = "details_vm_$animeId",
                  factory =
                    DetailsViewModel.Factory(
                      animeId = animeId,
                      animeRepository = animeRepository,
                      libraryRepository = libraryRepository,
                      downloadRepository = downloadRepository,
                      seedTitle = detailsSeeds[animeId]?.title,
                      seedPosterUrl = detailsSeeds[animeId]?.posterUrl,
                      seedPosterAlternates =
                        detailsSeeds[animeId]?.posterAlternates
                          ?: emptyList(),
                      seedTitleAlternates =
                        detailsSeeds[animeId]?.titleAlternates
                          ?: emptyList(),
                    ),
                )
              DetailsScreen(
                viewModel = detailsViewModel,
                sharedKey = sharedKey,
                animatedVisibilityScope = this@composable,
                preferredQualityLabel = effectiveQualityLabel,
                autoPlayNextEpisode = settings.autoPlayNextEpisode,
                enableSubtitlesByDefault = settings.enableSubtitlesByDefault,
                dataSaverEnabled = settings.dataSaverEnabled,
                onBackClick = { navController.popBackStack() },
                // fix230: related/similar seed.
                onOpenRelatedAnime = {
                    relatedAnimeId,
                    relatedSharedKey,
                    seedTitle,
                    seedPosterUrl,
                  ->
                  openDetails(
                    relatedAnimeId,
                    relatedSharedKey,
                    seedTitle,
                    seedPosterUrl,
                  )
                },
              )
            }
          }
          // 1.0.71: comics — see-all list, classic details, reader.
          // fix227: all three routes are gated here too (not only
          // by their entry points): locked = generic locked page,
          // expiry mid-page re-locks. Adult content lives only
          // behind the password gate.
          composable(MehrRoutes.COMIC_LIST) {
            AdultGateContent(
              adultPasswordStore = adultPasswordStore,
              onOpenGate = {
                navController.navigate(MehrRoutes.ADULT_SEARCH) {
                  launchSingleTop = true
                }
              },
            ) {
            val comicListViewModel: ComicBrowseViewModel =
              viewModel(
                key = "comic_list_vm",
                factory = ComicBrowseViewModel.Factory(comicRepository),
              )
            ComicListScreen(
              viewModel = comicListViewModel,
              onBackClick = { navController.popBackStack() },
              onOpenComicDetails = { comic -> openComicDetails(comic.id, comic) },
            )
            }
          }
          composable(
            route = MehrRoutes.COMIC_DETAILS,
            arguments =
              listOf(
                navArgument(MehrRoutes.COMIC_ARG_ID) { type = NavType.StringType }
              ),
          ) { backStackEntry ->
            AdultGateContent(
              adultPasswordStore = adultPasswordStore,
              onOpenGate = {
                navController.navigate(MehrRoutes.ADULT_SEARCH) {
                  launchSingleTop = true
                }
              },
            ) {
            val comicId =
              backStackEntry.arguments?.getString(MehrRoutes.COMIC_ARG_ID).orEmpty()
            val comicDetailsViewModel: ComicDetailsViewModel =
              viewModel(
                key = "comic_details_vm_$comicId",
                factory =
                  ComicDetailsViewModel.Factory(
                    comicId = comicId,
                    comicRepository = comicRepository,
                    comicDownloadRepository = comicDownloadRepository,
                    // fix252: clicked-card seed (title + cover
                    // + cover fallbacks) for the details page.
                    seedSummary = comicSeeds[comicId],
                  ),
              )
            ComicDetailsScreen(
              viewModel = comicDetailsViewModel,
              onBackClick = { navController.popBackStack() },
              onOpenReader = { chapterId, page ->
                openComicReader(comicId, chapterId, page)
              },
            )
            }
          }
          composable(
            route = MehrRoutes.COMIC_READER,
            arguments =
              listOf(
                navArgument(MehrRoutes.COMIC_ARG_ID) { type = NavType.StringType },
                navArgument(MehrRoutes.COMIC_ARG_CHAPTER_ID) {
                  type = NavType.StringType
                },
                navArgument(MehrRoutes.COMIC_ARG_PAGE) {
                  type = NavType.IntType
                  defaultValue = 0
                },
              ),
          ) { backStackEntry ->
            AdultGateContent(
              adultPasswordStore = adultPasswordStore,
              onOpenGate = {
                navController.navigate(MehrRoutes.ADULT_SEARCH) {
                  launchSingleTop = true
                }
              },
            ) {
            val comicId =
              backStackEntry.arguments?.getString(MehrRoutes.COMIC_ARG_ID).orEmpty()
            val chapterId =
              backStackEntry.arguments
                ?.getString(MehrRoutes.COMIC_ARG_CHAPTER_ID).orEmpty()
            val page =
              backStackEntry.arguments?.getInt(MehrRoutes.COMIC_ARG_PAGE) ?: 0
            val comicReaderViewModel: ComicReaderViewModel =
              viewModel(
                key = "comic_reader_vm_${comicId}_$chapterId",
                factory =
                  ComicReaderViewModel.Factory(
                    comicId = comicId,
                    initialChapterId = chapterId,
                    initialPage = page,
                    comicRepository = comicRepository,
                    comicDownloadRepository = comicDownloadRepository,
                  ),
              )
            ComicReaderScreen(
              viewModel = comicReaderViewModel,
              onBackClick = { navController.popBackStack() },
            )
            }
          }
          composable(MehrRoutes.DOWNLOADS) {
            val downloadsViewModel: DownloadsViewModel =
              viewModel(
                factory =
                  DownloadsViewModel.Factory(
                    downloadRepository = downloadRepository,
                    comicDownloadRepository = comicDownloadRepository,
                    comicRepository = comicRepository,
                  )
              )
            DownloadsScreen(
              viewModel = downloadsViewModel,
              isAdultUnlocked = { adultPasswordStore.isUnlockedThisSession },
              onDiscoverAnimeClick = { navigateToTab(MehrRoutes.ANIME) },
              onOpenComicReader = { comicId, chapterId, page ->
                openComicReader(comicId, chapterId, page)
              },
            )
          }
          composable(
            route = MehrRoutes.LIBRARY,
            arguments =
              listOf(
                navArgument(MehrRoutes.LIBRARY_ARG_TAB) {
                  type = NavType.StringType
                  defaultValue = LibraryTab.WATCHLIST.name
                }
              ),
          ) { backStackEntry ->
            val tabName = backStackEntry.arguments?.getString(MehrRoutes.LIBRARY_ARG_TAB).orEmpty()
            val initialTab =
              runCatching { LibraryTab.valueOf(tabName) }.getOrDefault(LibraryTab.WATCHLIST)
            // 1.0.50: the Library gets the SAME AdultPasswordStore
            // instance as the home Adults section, the adults search
            // and the section pages, so the session unlock is shared:
            // unlocking once unlocks all of them for the session,
            // closing the app locks them again.
            val libraryViewModel: LibraryViewModel =
              viewModel(
                factory =
                  LibraryViewModel.Factory(
                    libraryRepository = libraryRepository,
                    adultPasswordStore = adultPasswordStore,
                    comicRepository = comicRepository,
                    comicDownloadRepository = comicDownloadRepository,
                  )
              )
            val context = LocalContext.current
            LibraryScreen(
              viewModel = libraryViewModel,
              initialTab = initialTab,
              onOpenAnimeDetails = {
                  animeId,
                  sharedKey,
                  seedTitle,
                  seedPosterUrl,
                  seedPosterAlternates,
                  seedTitleAlternates,
                ->
                openDetails(
                  animeId,
                  sharedKey,
                  seedTitle,
                  seedPosterUrl,
                  seedPosterAlternates,
                  seedTitleAlternates,
                )
              },
              onOpenComicReader = { comicId, chapterId, page ->
                openComicReader(comicId, chapterId, page)
              },
              onDiscoverAnimeClick = { navigateToTab(MehrRoutes.ANIME) },
              onDontKnowPassword = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Aminnoo99"))
                context.startActivity(intent)
              },
              animatedVisibilityScope = this@composable,
            )
          }
          // fix220: assistant chat page. Its ViewModel (and the
          // search engine behind it) is created only here, when
          // the page opens; nothing assistant-related runs while
          // the page is closed.
          composable(MehrRoutes.ASSISTANT) {
            val assistantViewModel: AssistantViewModel =
              viewModel(
                key = "assistant_vm",
                factory =
                  AssistantViewModel.Factory(
                    animeRepository = animeRepository,
                    comicRepository = comicRepository,
                    adultPasswordStore = adultPasswordStore,
                  ),
              )
            AssistantScreen(
              viewModel = assistantViewModel,
              onBackClick = { navController.popBackStack() },
              onOpenAnimeDetails = {
                  animeId,
                  sharedKey,
                  seedTitle,
                  seedPosterUrl,
                  seedPosterAlternates,
                  seedTitleAlternates,
                ->
                openDetails(
                  animeId,
                  sharedKey,
                  seedTitle,
                  seedPosterUrl,
                  seedPosterAlternates,
                  seedTitleAlternates,
                )
              },
              onOpenComicDetails = { comicId, seed ->
                openComicDetails(comicId, seed)
              },
              onNavigate = { destination ->
                when (destination) {
                  AssistantDestination.HOME ->
                    navigateToTab(MehrRoutes.HOME)
                  AssistantDestination.ANIME ->
                    navigateToTab(MehrRoutes.ANIME)
                  AssistantDestination.SEARCH ->
                    navController.navigate(MehrRoutes.searchRoute()) {
                      launchSingleTop = true
                    }
                  AssistantDestination.ADULT_SEARCH ->
                    navController.navigate(MehrRoutes.ADULT_SEARCH) {
                      launchSingleTop = true
                    }
                  AssistantDestination.DOWNLOADS ->
                    navigateToTab(MehrRoutes.DOWNLOADS)
                  AssistantDestination.LIBRARY ->
                    navigateToTab(
                      MehrRoutes.libraryRoute(LibraryTab.WATCHLIST)
                    )
                  AssistantDestination.SETTINGS ->
                    navigateToTab(MehrRoutes.SETTINGS)
                  AssistantDestination.COMIC_LIST ->
                    // fix225: defense in depth — the comic list has
                    // no gate of its own, so a locked session goes
                    // to the gated adult search instead.
                    if (adultPasswordStore.isUnlockedThisSession) {
                      navController.navigate(MehrRoutes.COMIC_LIST) {
                        launchSingleTop = true
                      }
                    } else {
                      navController.navigate(MehrRoutes.ADULT_SEARCH) {
                        launchSingleTop = true
                      }
                    }
                  AssistantDestination.NONE -> Unit
                }
              },
            )
          }
          composable(MehrRoutes.SETTINGS) {
            val settingsViewModel: SettingsViewModel =
              viewModel(
                factory =
                  SettingsViewModel.Factory(
                    appContext = appContext,
                    settingsRepository = settingsRepository,
                    libraryRepository = libraryRepository,
                    animeRepository = animeRepository,
                    downloadRepository = downloadRepository,
                    comicDownloadRepository = comicDownloadRepository,
                  )
              )
            SettingsScreen(viewModel = settingsViewModel)
          }
        }
    }
    }

    // 1.0.20 (Neon/Manga/Royal): full-screen sample overlays — Neon
    // scanlines, Manga halftone, double-gold screen frame. Plain
    // Boxes: they never take taps (content underneath stays
    // clickable) and sit above the screens but below the splash
    // overlay and any dialog/menu (separate windows). No-op in
    // every other theme.
    ThemeScreenOverlays()

    // fix220 sample 2: the floating assistant button sits at the
    // bottom of every page (above the bottom nav when it shows),
    // except on the assistant page itself and during the splash.
    if (splashFinished && currentRoute != MehrRoutes.ASSISTANT) {
      AssistantFab(
        onClick = {
          navController.navigate(MehrRoutes.ASSISTANT) {
            launchSingleTop = true
          }
        },
        modifier =
          Modifier
            .align(Alignment.BottomEnd)
            .padding(
              end = 16.dp,
              bottom = if (showBottomBar) 96.dp else 22.dp,
            ),
      )
    }

    // fix246 sample 1: floating update bubble at the bottom, only
    // while an update waits, only on top-level pages (never over the
    // player, details, search, assistant or Settings itself). Tap
    // goes to Settings; closing hides it for this launch and the
    // red dot in Settings stays.
    val showUpdateBubble =
      splashFinished &&
        !appUpdateBubbleDismissed &&
        appUpdateState.updateAvailable &&
        currentRoute != MehrRoutes.SETTINGS &&
        currentRoute != MehrRoutes.ASSISTANT &&
        currentRoute?.startsWith(MehrRoutes.SEARCH_BASE) != true &&
        currentRoute?.startsWith(MehrRoutes.SECTION_BASE) != true &&
        currentRoute?.startsWith("details/") != true &&
        currentRoute?.startsWith("comic/") != true
    if (showUpdateBubble) {
      AppUpdateBubble(
        onOpenSettings = { navigateToTab(MehrRoutes.SETTINGS) },
        onDismiss = { appUpdateBubbleDismissed = true },
        modifier =
          Modifier.align(Alignment.BottomCenter)
            .padding(bottom = if (showBottomBar) 96.dp else 22.dp),
      )
    }

    // fix249: intro overlay - crescent moon, red manga wave first,
    // then the name written right-to-left. Tap anywhere skips.
    if (!splashFinished) {
      val progress = splashProgress.value
      // Wave phase: first ~55% of the 1400ms timeline.
      val waveProgress = (progress / 0.55f).coerceIn(0f, 1f)
      // Name phase: starts at 35%, done by 90% (~770ms, readable).
      val nameProgress = ((progress - 0.35f) / 0.55f).coerceIn(0f, 1f)
      val moonProgress = (progress / 0.45f).coerceIn(0f, 1f)
      AnimatedVisibility(
        visibleState = splashTransitionState,
        enter = fadeIn(animationSpec = tween(durationMillis = 200)),
        exit =
          slideOutVertically(
            animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
            targetOffsetY = { -it },
          ) + fadeOut(animationSpec = tween(durationMillis = 280)),
        modifier = Modifier.fillMaxSize().testTag("mehr_splash_overlay"),
      ) {
        Box(
          modifier =
            Modifier.fillMaxSize()
              .background(MaterialTheme.colorScheme.background)
              .clickable { splashFinished = true },
          contentAlignment = Alignment.Center,
        ) {
          // Red manga wave: three expanding rings from the center.
          Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = size.maxDimension * 0.62f
            for (ring in 0..2) {
              val ringProgress =
                (waveProgress - ring * 0.18f).coerceIn(0f, 1f)
              if (ringProgress > 0f) {
                drawCircle(
                  color = Color(0xFFE53935).copy(
                    alpha = (1f - ringProgress) * 0.55f
                  ),
                  radius = maxRadius * ringProgress,
                  center = center,
                  style = Stroke(width = 3.dp.toPx()),
                )
              }
            }
          }
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            // Crescent moon logo, drawn so it follows the dark theme.
            val splashBackground = MaterialTheme.colorScheme.background
            Canvas(
              modifier =
                Modifier.size(96.dp)
                  .scale(0.8f + 0.2f * moonProgress)
                  .alpha(moonProgress)
            ) {
              val radius = size.minDimension / 2f
              val center = Offset(size.width / 2f, size.height / 2f)
              drawCircle(
                color = Color(0xFFF5F0E6),
                radius = radius,
                center = center,
              )
              // Offset cut-out turns the disc into a crescent.
              drawCircle(
                color = splashBackground,
                radius = radius * 0.82f,
                center = Offset(
                  center.x + radius * 0.42f,
                  center.y - radius * 0.28f,
                ),
              )
              drawCircle(
                color = Color(0xFFE53935),
                radius = radius * 0.16f,
                center = Offset(
                  center.x + radius * 0.55f,
                  center.y - radius * 0.45f,
                ),
              )
            }
            // Name written at a readable pace: clip reveal from the right keeps the
            // Persian letters joined while it appears letter by letter.
            Box(
              modifier =
                Modifier.drawWithContent {
                  clipRect(
                    left = size.width * (1f - nameProgress),
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                  ) {
                    this@drawWithContent.drawContent()
                  }
                }
            ) {
              MehrAnimeLogo(
                size = MehrAnimeLogoSize.LARGE,
                showWordmark = true,
              )
            }
          }
        }
      }
    }
  }
}

/**
 * fix227: gate wrapper for the comic routes (list / details /
 * reader). Locked: only a generic locked page with a button into
 * the existing password gate — no title, no cover, and the wrapped
 * ViewModel is not even created, so nothing loads behind the lock.
 * The gate is re-checked on ON_RESUME (returning from the gate)
 * and every 15 s while the page stays open, so a subscription
 * expiring mid-page re-locks immediately.
 */
@Composable
private fun AdultGateContent(
  adultPasswordStore: AdultPasswordStore,
  onOpenGate: () -> Unit,
  content: @Composable () -> Unit,
) {
  var gateOpen by remember {
    mutableStateOf(adultPasswordStore.isUnlockedThisSession)
  }
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        gateOpen = adultPasswordStore.isUnlockedThisSession
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }
  LaunchedEffect(Unit) {
    while (true) {
      delay(15_000L)
      gateOpen = adultPasswordStore.isUnlockedThisSession
    }
  }
  if (gateOpen) {
    content()
  } else {
    Column(
      modifier = Modifier.fillMaxSize().padding(24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
    ) {
      Text(
        text = stringResource(R.string.adults_locked_title),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onBackground,
      )
      Text(
        text = stringResource(R.string.adults_locked_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
      )
      Button(onClick = onOpenGate) {
        Text(text = stringResource(R.string.assistant_open_gate))
      }
    }
  }
}
