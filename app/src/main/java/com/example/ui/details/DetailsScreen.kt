@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.details

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.MovieFilter
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamingSource
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import com.example.domain.model.WatchlistStatus
import com.example.ui.components.DetailsRefreshButton
import com.example.ui.components.EpisodeSortButton
import com.example.ui.components.GenreTrigger
import com.example.ui.components.MehrToastHost
import com.example.ui.components.rememberMehrToastState
import com.example.ui.details.components.DetailsActionSection
import com.example.ui.details.components.DetailsCharactersRow
import com.example.ui.details.components.DetailsContinueBanner
import com.example.ui.details.components.DetailsCountdownCard
import com.example.ui.details.components.DetailsEpisodeCard
import com.example.ui.details.components.DetailsHeroHeader
import com.example.ui.details.components.DetailsLoadingShimmer
import com.example.ui.details.DetailsRelatedTab
import com.example.ui.details.components.DetailsRelatedAnimeRow
import com.example.ui.details.components.DetailsRelatedTabSwitch
import com.example.ui.details.components.DetailsSeasonChipsRow
import com.example.ui.details.components.DetailsSeasonTabsRow
import com.example.ui.details.components.DetailsStudioRow
import com.example.ui.details.components.DetailsSynopsisCard
import com.example.ui.details.components.DetailsWatchlistStatusRow
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.toPersianNumber
import com.example.ui.player.PlayerActivity
import com.example.ui.player.PlayerQualityOption
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import com.example.ui.webview.WebViewPlayerActivity

@Composable
fun DetailsScreen(
  viewModel: DetailsViewModel,
  sharedKey: String,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  preferredQualityLabel: String = "720p",
  autoPlayNextEpisode: Boolean = true,
  enableSubtitlesByDefault: Boolean = true,
  dataSaverEnabled: Boolean = false,
  onBackClick: () -> Unit,
  // fix230: (id, sharedKey, seedTitle, seedPosterUrl)
  onOpenRelatedAnime: (Int, String, String?, String?) -> Unit =
    { _, _, _, _ -> },
  onPlayEpisode: (Anime, Episode, StreamAudioType) -> Unit = { _, _, _ -> },
  onDownloadEpisode: (Anime, Episode, StreamAudioType) -> Unit = { _, _, _ -> },
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val streamResolutionState by viewModel.streamResolutionState.collectAsStateWithLifecycle()
  val refreshState by viewModel.refreshState.collectAsStateWithLifecycle()
  var mappingDialogTarget by remember { mutableStateOf<StreamResolutionState.Failed?>(null) }
  var pendingDownloadTarget by remember { mutableStateOf<Episode?>(null) }
  // 1.0.5: library-status dialog (same AlertDialog + radio-row pattern
  // as the download quality picker below).
  var statusDialogOpen by remember { mutableStateOf(false) }
  // fix267: pending ADM handoff awaiting the header warning.
  var pendingAdmEvent by remember {
    mutableStateOf<DownloadFeedbackEvent.SendToAdm?>(null)
  }
  val toastState = rememberMehrToastState()

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      // M-P11: only start the download when the permission was actually granted.
      if (granted) {
        pendingDownloadTarget?.let { viewModel.requestDownload(it, preferredQualityLabel) }
      } else {
        toastState.show(context.getString(R.string.downloads_permission_denied_msg), isError = true)
      }
      pendingDownloadTarget = null
    }

  fun startDownloadWithPermission(anime: Anime, episode: Episode) {
    onDownloadEpisode(anime, episode, StreamAudioType.PERSIAN_SUB)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
          PackageManager.PERMISSION_GRANTED
      if (!granted) {
        pendingDownloadTarget = episode
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        return
      }
    }
    // 1.0.19: resolves the episode's qualities first, then shows the
    // anchored download menu on the episode row — the download itself
    // starts from the menu.
    viewModel.requestDownload(episode, preferredQualityLabel)
  }

  LaunchedEffect(Unit) {
    viewModel.downloadFeedback.collect { event ->
      // 1.0.15: ADM handoff — the intent fires here (UI layer). When ADM
      // is missing or rejects the intent, toast and fall back to the
      // in-app download with the same episode + quality.
      if (event is DownloadFeedbackEvent.SendToAdm) {
        // fix267: header-bound link — warn before ADM.
        if (event.needsHeaders) {
          pendingAdmEvent = event
          return@collect
        }
        if (AdmSender.sendToAdm(context, event.url)) {
          toastState.show(
            context.getString(R.string.downloads_sent_to_adm_msg),
            isError = false,
          )
        } else {
          toastState.show(
            context.getString(R.string.downloads_adm_not_installed_msg),
            isError = true,
          )
          viewModel.resolveAndDownload(event.episode, event.qualityLabel)
        }
        return@collect
      }
      val (message, isError) =
        when (event) {
          is DownloadFeedbackEvent.Started ->
            context.getString(
              R.string.downloads_started_msg,
              toPersianNumber(event.episodeNumber),
            ) to false
          DownloadFeedbackEvent.NoDirectLink ->
            context.getString(R.string.downloads_no_direct_link_msg) to true
          is DownloadFeedbackEvent.SendToAdm ->
            // Unreachable: handled above, before the generic toast.
            "" to false
        }
      toastState.show(message, isError = isError)
    }
  }

  // fix232/fix233: manual «آپدیت» result, three states —
  // success with the added count, «no update needed» when
  // everything was already current, error only when the
  // check failed outright.
  pendingAdmEvent?.let { event ->
    AlertDialog(
      onDismissRequest = { pendingAdmEvent = null },
      title = { Text(text = stringResource(R.string.adm_header_warning_title)) },
      text = { Text(text = stringResource(R.string.adm_header_warning)) },
      confirmButton = {
        TextButton(
          onClick = {
            pendingAdmEvent = null
            if (AdmSender.sendToAdm(context, event.url)) {
              toastState.show(
                context.getString(R.string.downloads_sent_to_adm_msg),
                isError = false,
              )
            } else {
              toastState.show(
                context.getString(R.string.downloads_adm_not_installed_msg),
                isError = true,
              )
              viewModel.resolveAndDownload(event.episode, event.qualityLabel)
            }
          },
        ) {
          Text(text = stringResource(R.string.adm_continue))
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            pendingAdmEvent = null
            viewModel.resolveAndDownload(event.episode, event.qualityLabel)
          },
        ) {
          Text(text = stringResource(R.string.download_internal))
        }
      },
    )
  }

  LaunchedEffect(Unit) {
    viewModel.refreshResult.collect { result ->
      when {
        result.addedCount > 0 ->
          toastState.show(
            context.getString(
              R.string.details_refresh_added,
              toPersianNumber(result.addedCount),
            )
          )
        result.failed ->
          toastState.show(
            context.getString(R.string.details_refresh_error),
            isError = true,
          )
        else ->
          toastState.show(
            context.getString(R.string.details_refresh_none)
          )
      }
    }
  }

  // 1.0.2: broken-link report confirmation (stored locally, no server yet).
  LaunchedEffect(Unit) {
    viewModel.reportFeedback.collect { stored ->
      toastState.show(
        context.getString(
          if (stored) R.string.details_report_broken_link_done
          else R.string.details_report_broken_link_failed
        ),
        isError = !stored,
      )
    }
  }

  // M-P10: the watchlist toast comes only from the toggle result, never
  // optimistically on tap.
  LaunchedEffect(Unit) {
    viewModel.watchlistToggled.collect { nowInWatchlist ->
      toastState.show(
        context.getString(
          if (nowInWatchlist) R.string.details_watchlist_added_toast
          else R.string.details_watchlist_removed_toast
        )
      )
    }
  }

  // 1.0.5: the status toast comes only from the stored result, never
  // optimistically on tap — same rule as the watchlist toggle above.
  LaunchedEffect(Unit) {
    viewModel.watchlistStatusChanged.collect { status ->
      toastState.show(
        context.getString(
          R.string.library_status_updated,
          context.getString(status.labelRes),
        )
      )
    }
  }

  LaunchedEffect(streamResolutionState) {
    val resolved = streamResolutionState as? StreamResolutionState.Resolved ?: return@LaunchedEffect
    val directLinks = resolved.result.links.filter { it.isDirectHlsOrVideo }
    val successState = uiState as? DetailsUiState.Success
    // Resume position: per-episode progress first, then the anime-level
    // continue-watching row as a fallback.
    val episodeProgress =
      successState?.episodeProgressByKey?.progressFor(
        resolved.episode,
        successState.currentSeasonNumber,
      )
    val initialPositionMs =
      episodeProgress?.positionMs?.takeIf { it > 0L }
        ?: if (successState?.continueProgress?.episodeNumber == resolved.episode.episodeNumber) {
          successState.continueProgress.positionMs
        } else {
          0L
        }
    val resolvedEpisodeTitle =
      resolved.episode.title.ifBlank {
        context.getString(
          R.string.episode_fallback_title,
          toPersianNumber(resolved.episode.episodeNumber),
        )
      }

    if (directLinks.isNotEmpty()) {
      val qualityOptions =
        directLinks.map { link ->
          PlayerQualityOption(
            url = link.url,
            qualityLabel = link.qualityLabel,
            // 1.0.10: the per-quality subtitle file (Filmjoo) rides
            // with the option so the player can hand it to an
            // external player; null for Animex / Bolbol / local.
            subtitleUrl = link.subtitleUrl,
            referer = link.headers["Referer"].orEmpty(),
            userAgent =
              link.headers["User-Agent"].orEmpty().ifBlank {
                JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
              },
          )
        }
      // 1.0.29: the player only ever receives AIRED episodes — the
      // visible list keeps unaired ("به‌زودی") rows, but auto-play-next
      // must never land on one (the 1.0.3 ViewModel filter is gone, so
      // this is the guard now). The resolved episode itself is always
      // aired (only aired rows are tappable), so this list is never
      // empty here; both arrays come from the same filtered list, so
      // numbers and titles stay aligned.
      val animeEpisodes = resolved.anime.episodes.filter { it.isAired }
      context.startActivity(
        PlayerActivity.createIntent(
          context = context,
          animeId = resolved.anime.id,
          animeTitle = resolved.anime.cleanTitle,
          coverImageUrl = resolved.anime.coverImageUrl,
          episodeNumber = resolved.episode.episodeNumber,
          episodeTitle = resolvedEpisodeTitle,
          // 1.0.2: the player saves per-episode progress keyed by
          // (season, episode), so the effective season goes with the intent.
          seasonNumber =
            resolved.episode.effectiveSeasonNumber(successState?.currentSeasonNumber),
          // 1.0.2: dub removed — playback is always Persian subtitle.
          audioType = StreamAudioType.PERSIAN_SUB,
          // 1.0.2: source names are never shown in the UI; the player keeps
          // the value only as an internal extra (the active source of
          // these links, so its source-level fallback can exclude it).
          sourceName = resolved.result.activeSource.persianName,
          // 1.0.55: the exact source — every adult source shares the
          // persianName "بزرگسالان", so the name alone cannot tell the
          // player which source failed (it always guessed HANIME).
          sourceId = resolved.result.activeSource.name,
          initialPositionMs = initialPositionMs,
          qualityOptions = qualityOptions,
          preferredQualityLabel = preferredQualityLabel,
          autoPlayNextEpisode = autoPlayNextEpisode,
          enableSubtitlesByDefault = enableSubtitlesByDefault,
          dataSaverEnabled = dataSaverEnabled,
          episodeNumbers = animeEpisodes.map { it.episodeNumber }.toIntArray(),
          episodeTitles =
            ArrayList(
              animeEpisodes.map { ep ->
                ep.title.ifBlank {
                  context.getString(
                    R.string.episode_fallback_title,
                    toPersianNumber(ep.episodeNumber),
                  )
                }
              }
            ),
        )
      )
    } else {
      val embedLink = resolved.result.links.firstOrNull()
      if (embedLink != null) {
        context.startActivity(
          WebViewPlayerActivity.createIntent(
            context = context,
            url = embedLink.url,
            title = "${resolved.anime.cleanTitle} - $resolvedEpisodeTitle",
            // 1.0.2: no source name in the UI (internal extra only).
            sourceName = embedLink.source.persianName,
            referer = embedLink.headers["Referer"].orEmpty(),
          )
        )
      } else {
        // C8: resolved, but zero links at all — show the failure dialog instead
        // of silently clearing the state. Do not clear here; the dialog's
        // dismiss/retry actions clear it.
        viewModel.failResolution(
          resolved,
          context.getString(R.string.stream_error_title),
        )
        return@LaunchedEffect
      }
    }
    viewModel.clearResolutionState()
  }

  // 1.0.20 (Glass): live blurred backdrop (banner when present, else
  // cover) behind the details. Loading/error states have no anime yet,
  // so they fall back to the plain Glass background colour.
  val detailsAnime = (uiState as? DetailsUiState.Success)?.anime
  GlassBackground(
    posterUrl = detailsAnime?.bannerImageUrl ?: detailsAnime?.coverImageUrl,
    modifier = modifier,
  ) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    when (val state = uiState) {
      DetailsUiState.Loading -> {
        DetailsLoadingShimmer(
          modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("details_loading")
        )
      }

      is DetailsUiState.Error -> {
        DetailsErrorView(
          message = state.message,
          onBackClick = onBackClick,
          onRetry = viewModel::retry,
          modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp),
        )
      }

      is DetailsUiState.Success -> {
        val anime = state.anime
        // 1.0.29: grouped adult titles show "همهٔ قسمت‌ها" as the
        // episode-list header — Hanime titles are single-episode by
        // construction, so >1 episode means grouped (AdultResolver
        // grouping). Every other title keeps the normal header.
        val episodesHeaderTitle =
          if (SourceIds.kindOf(anime.id) == SourceIds.SourceKind.HANIME &&
            state.visibleEpisodes.size > 1
          ) {
            stringResource(R.string.details_all_episodes)
          } else {
            stringResource(R.string.details_episodes_title)
          }
        // 1.0.2: resolving is shown as a small spinner on the episode row
        // itself (see DetailsEpisodeCard) — no modal overlay any more.
        val resolvingEpisodeNumber =
          (streamResolutionState as? StreamResolutionState.Resolving)?.episodeNumber
        // 1.0.29: the episode list is the ViewModel's visibleEpisodes —
        // the selected season only (or all episodes when the title
        // carries no season info). The season chips above are the
        // season indicator now; there are no per-group headers any
        // more, so the list is one flat list.
        val visibleEpisodes = state.visibleEpisodes
        // 1.0.71: episode order — oldest first by default for every
        // kind (anime/hentai/sex-video), sort capsule reverses.
        // Explicit (season, episode) sort, not source order: the
        // sources do not all send oldest first.
        var episodesNewestFirst by remember(anime.id) { mutableStateOf(false) }
        val sortedEpisodes =
          visibleEpisodes.sortedWith(
            compareBy(
              { episode: Episode -> episode.seasonNumber ?: 0 },
              { episode: Episode -> episode.episodeNumber },
            )
          )
        val displayedEpisodes =
          if (episodesNewestFirst) sortedEpisodes.reversed() else sortedEpisodes
        // 1.0.34: Related/Similar tab — pure UI state, resets per anime.
        // No pick yet = follow the default (Related when it has items,
        // otherwise Similar); once the user picks a tab it sticks, even
        // if the other list lands later.
        var pickedRelatedTab by remember(anime.id) { mutableStateOf<DetailsRelatedTab?>(null) }
        val defaultRelatedTab =
          if (anime.relations.isNotEmpty()) DetailsRelatedTab.RELATED else DetailsRelatedTab.SIMILAR
        val relatedTab = pickedRelatedTab ?: defaultRelatedTab

        LazyColumn(
          modifier =
            Modifier.fillMaxWidth()
              .widthIn(max = 760.dp)
              .navigationBarsPadding()
              .testTag("details_content_list"),
          contentPadding = PaddingValues(bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
          item(key = "details_hero") {
            DetailsHeroHeader(
              anime = anime,
              // 1.0.12: the "last watched episode" badge sits above the
              // title (Solution 2 from Amin's choice) — see the hero.
              highestWatchedEpisodeNumber = state.highestWatchedEpisode?.episodeNumber,
              sharedKey = sharedKey,
              sharedTransitionScope = sharedTransitionScope,
              animatedVisibilityScope = animatedVisibilityScope,
              onBackClick = onBackClick,
              // fix230: all hero poster candidates dead ->
              // borrow the same title's poster from the
              // next source.
              onPosterAllFailed = { viewModel.onHeroPosterFailed() },
            )
          }

          item(key = "details_actions") {
            DetailsActionSection(
              isInWatchlist = state.isInWatchlist,
              continueProgress = state.continueProgress,
              // 1.0.17: no watchlist button for adult titles — they never
              // go to the Library (filtered out of Home/Library too).
              // 1.0.59: same for hentai fallback rows (minted ids).
              showWatchlistButton =
                SourceIds.kindOf(anime.id) != SourceIds.SourceKind.HANIME &&
                  SourceIds.kindOf(anime.id) != SourceIds.SourceKind.HENTAI_FALLBACK &&
                  SourceIds.kindOf(anime.id) != SourceIds.SourceKind.ANIMATION,
              onPlayClick = {
                val targetEpNumber = state.continueProgress?.episodeNumber ?: 1
                val targetEp =
                  anime.episodes.firstOrNull { it.episodeNumber == targetEpNumber }
                // m-P3: the saved episode is gone from the list — say so and do
                // not silently play episode 1 instead.
                if (targetEp == null && state.continueProgress != null &&
                  anime.episodes.isNotEmpty()
                ) {
                  toastState.show(context.getString(R.string.details_resume_episode_missing), isError = true)
                } else {
                  // m-P2: the synthetic fallback title is built here, for the
                  // episode actually being played, not hard-coded to "قسمت ۱".
                  val episodeToPlay =
                    targetEp
                      ?: Episode(
                        animeId = anime.id,
                        episodeNumber = targetEpNumber,
                        title =
                          "${context.getString(R.string.episode_prefix)} " +
                            toPersianNumber(targetEpNumber),
                      )
                  // 1.0.2: resume always plays Persian subtitle — no dialog,
                  // and old saved dub rows are never replayed as dub.
                  onPlayEpisode(anime, episodeToPlay, StreamAudioType.PERSIAN_SUB)
                  viewModel.resolveAndPlay(episodeToPlay)
                }
              },
              onToggleWatchlist = {
                // M-P10: no toast here — it comes from viewModel.watchlistToggled.
                viewModel.toggleWatchlist()
              },
              onShareClick = {
                // 1.0.10: no external catalogue link any more — source
                // anime have negative ids, so an anilist.co/anime/<id>
                // URL would be a dead link. The share is just the
                // title + app name (details_share_text is 1-arg now).
                val shareBody = context.getString(R.string.details_share_text, anime.cleanTitle)
                val sendIntent =
                  Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, anime.cleanTitle)
                    putExtra(Intent.EXTRA_TEXT, shareBody)
                  }
                context.startActivity(
                  Intent.createChooser(sendIntent, context.getString(R.string.details_share))
                )
              },
            )
          }

          // 1.0.5: library status — only while the anime is in the
          // watchlist. The row shows the current status; the dialog
          // (below, same pattern as the quality picker) changes it.
          if (state.isInWatchlist) {
            item(key = "details_watchlist_status") {
              DetailsWatchlistStatusRow(
                currentStatus = state.watchlistStatus ?: WatchlistStatus.PLANNING,
                onChangeStatusClick = { statusDialogOpen = true },
              )
            }
          }

          // 1.0.5: countdown to the next episode — only for a
          // currently-airing anime with a known future airing time.
          // A null timeUntilAiringSec means "unknown", never "now".
          val nextAiring = anime.nextAiringEpisode
          if (nextAiring != null &&
            nextAiring.timeUntilAiringSec != null &&
            nextAiring.timeUntilAiringSec > 0L
          ) {
            item(key = "details_next_airing") {
              DetailsCountdownCard(nextAiring = nextAiring)
            }
          }

          item(key = "details_synopsis") {
            DetailsSynopsisCard(description = anime.description)
          }

          // 1.0.71: the small «ژانرها» trigger — tap expands every
          // genre as chips, tap again hides them. Same component on
          // anime / hentai / sex-video / comic details.
          if (anime.genres.isNotEmpty()) {
            item(key = "details_genres") {
              GenreTrigger(genres = anime.genres, stateKey = anime.id.toString())
            }
          }

          // 1.0.5: animation studio (already in the details query +
          // mapper). 1.0.12: the trailer is gone entirely (Amin asked
          // to remove it) — no trailer section any more.
          anime.studioName?.takeIf { it.isNotBlank() }?.let { studioName ->
            item(key = "details_studio") {
              DetailsStudioRow(studioName = studioName)
            }
          }

          // fix209 workB: sex-video enrich row — trailer/premium
          // label, uploader, upload date. Only what is known
          // shows; nothing is guessed.
          if (
            anime.isTrailer || anime.isPremium ||
            !anime.uploaderName.isNullOrBlank() ||
            anime.publishedAtUnix != null
          ) {
            item(key = "details_sexvideo_meta") {
              Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                if (anime.isTrailer || anime.isPremium) {
                  Text(
                    text = stringResource(
                      if (anime.isPremium) {
                        R.string.details_premium_label
                      } else {
                        R.string.details_trailer_label
                      },
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                  )
                }
                anime.uploaderName?.takeIf { it.isNotBlank() }?.let {
                  Text(
                    text = stringResource(
                      R.string.details_uploader_label, it,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                  )
                }
                anime.publishedAtUnix?.let { unix ->
                  val dateText =
                    java.text.SimpleDateFormat(
                      "yyyy/MM/dd", java.util.Locale.US,
                    ).format(java.util.Date(unix * 1000L))
                  Text(
                    text = stringResource(
                      R.string.details_upload_date_label, dateText,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                  )
                }
              }
            }
          }


          // 1.0.29: season selection, under the hero. The chips are the
          // in-page selector (one per season of THIS anime, shown only
          // when there is more than one); the old tabs row is
          // cross-anime navigation (prequel/sequel ids) and renders
          // only when the chain actually leaves this anime — so the
          // two never double up as "season" UI, and a lone self-tab
          // (the no-relations case) no longer shows at all.
          val hasCrossAnimeSeasons = state.seasonTabs.any { it.animeId != anime.id }
          val showSeasonChips = state.availableSeasons.size > 1
          if (hasCrossAnimeSeasons || showSeasonChips) {
            item(key = "details_seasons") {
              Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (hasCrossAnimeSeasons) {
                  DetailsSeasonTabsRow(
                    seasons = state.seasonTabs,
                    selectedSeasonAnimeId = state.selectedSeasonAnimeId,
                    onSelectSeason = viewModel::selectSeason,
                  )
                }
                if (showSeasonChips) {
                  DetailsSeasonChipsRow(
                    seasons = state.availableSeasons,
                    selectedSeason = state.selectedSeasonNumber,
                    onSelectSeason = viewModel::selectSeasonNumber,
                  )
                }
              }
            }
          }

          item(key = "details_episodes_header") {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Box(modifier = Modifier.weight(1f)) {
                HomeSectionHeader(
                  title = episodesHeaderTitle,
                  showSeeAll = false,
                )
              }
              // fix232/fix233: «آپدیت» capsule — every
              // section, even with an empty/single-episode
              // list. Progress is a generic checking label;
              // source names are never shown.
              DetailsRefreshButton(
                // fix254: the automatic rescue spins the same
                // capsule, so entry healing is visible.
                isRefreshing =
                  refreshState.isRefreshing || state.isAutoRescuing,
                progressText =
                  if (refreshState.isRefreshing ||
                    state.isAutoRescuing
                  ) {
                    stringResource(
                      R.string.details_refresh_checking,
                    )
                  } else {
                    null
                  },
                onClick = { viewModel.refreshEpisodes() },
                modifier =
                  Modifier.padding(
                    end = if (visibleEpisodes.size > 1) 8.dp else 16.dp,
                  ),
              )
              if (visibleEpisodes.size > 1) {
                EpisodeSortButton(
                  newestFirst = episodesNewestFirst,
                  onToggle = { episodesNewestFirst = !episodesNewestFirst },
                  modifier = Modifier.padding(end = 16.dp),
                )
              }
            }
          }

          // 1.0.12: the continue banner below is driven by
          // state.continueProgress; the highest-watched episode is
          // shown as the badge above the title (hero) instead of a
          // standalone line here.
          val resumeProgress = state.continueProgress
          if (resumeProgress != null &&
            resumeProgress.progressFraction > 0f &&
            resumeProgress.progressFraction < 1f
          ) {
            item(key = "details_continue_banner") {
              DetailsContinueBanner(
                continueProgress = resumeProgress,
                durationMinutes = anime.durationMinutes,
                onContinueClick = {
                  val targetEp =
                    anime.episodes.firstOrNull { it.episodeNumber == resumeProgress.episodeNumber }
                      ?: Episode(
                        animeId = anime.id,
                        episodeNumber = resumeProgress.episodeNumber,
                        title =
                          "${context.getString(R.string.episode_prefix)} " +
                            toPersianNumber(resumeProgress.episodeNumber),
                      )
                  viewModel.playEpisode(targetEp)
                },
              )
            }
          }

          if (visibleEpisodes.isEmpty()) {
            item(key = "details_episodes_empty") {
              DetailsEpisodesEmptyCard(
                isRescuing = state.isAutoRescuing,
                rescueFailed = state.autoRescueFailed,
                onRetry = { viewModel.refreshEpisodes() },
              )
            }
          } else {
            // 1.0.29: one flat list — the selected season only (see
            // visibleEpisodes above). No per-group season headers:
            // the chips are the season indicator now.
            items(
              items = displayedEpisodes,
              key = { ep ->
                val season = ep.effectiveSeasonNumber(state.currentSeasonNumber)
                "${anime.id}_s${season ?: 0}_ep_${ep.episodeNumber}"
              },
            ) { episode ->
                val progress =
                  state.episodeProgressByKey.progressFor(
                    episode,
                    state.currentSeasonNumber,
                  )
                DetailsEpisodeCard(
                  episode = episode,
                  rowSeasonNumber = episode.effectiveSeasonNumber(state.currentSeasonNumber),
                  durationMinutes = anime.durationMinutes,
                  // 1.0.12: episode rows use the anime poster as their
                  // thumbnail (no source sends per-episode stills).
                  coverImageUrl = anime.coverImageUrl,
                  downloadItem = state.episodeDownloads[episode.episodeNumber],
                  progress = progress,
                  isResolving = resolvingEpisodeNumber == episode.episodeNumber,
                  isReportDisabled =
                    episodeProgressKey(episode, state.currentSeasonNumber) in
                      state.reportedBrokenLinks,
                  onPlayEpisode = {
                    // 1.0.2: episode tap plays Persian subtitle directly —
                    // no dub/sub choice dialog any more.
                    viewModel.playEpisode(episode)
                  },
                  onDownloadEpisode = {
                    startDownloadWithPermission(anime, episode)
                  },
                  // 1.0.19: the anchored download menu lives on this
                  // row's download button — only the episode whose
                  // qualities were just resolved shows it (episode
                  // numbers are unique within one season's list).
                  downloadMenuChoice =
                    state.downloadMenuChoice?.takeIf {
                      it.episode.episodeNumber == episode.episodeNumber
                    },
                  onDownloadMenuDismiss = viewModel::dismissDownloadMenu,
                  onDownloadMenuConfirm = viewModel::confirmDownloadQuality,
                  onDownloadMenuSendToAdm = viewModel::confirmDownloadWithAdm,
                  onReportBrokenLink = {
                    viewModel.reportBrokenLink(episode)
                  },
                )
              }
          }

          // 1.0.5: characters (separate extras query — hidden until
          // the extras land). Relations below were already a row.
          if (anime.characters.isNotEmpty()) {
            item(key = "details_characters") {
              DetailsCharactersRow(characters = anime.characters)
            }
          }

          // 1.0.29: "مرتبط‌ها" slot (below the episodes) —
          // DetailsRelatedAnimeRow already exists in
          // DetailsComponents.kt and lights up as soon as the
          // repository fills anime.relations (Worker C owns the
          // data); nothing further to wire here.
          // 1.0.34: the section shows when EITHER tab has items; the
          // switch flips between franchise Related and genre Similar.
          // An empty selected tab shows an honest empty line, never a
          // fake list; both tabs hidden means the whole section hides.
          if (anime.relations.isNotEmpty() || state.similarAnime.isNotEmpty()) {
            item(key = "details_related_anime") {
              Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                DetailsRelatedTabSwitch(
                  selected = relatedTab,
                  onSelect = { pickedRelatedTab = it },
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                val shownRelations =
                  if (relatedTab == DetailsRelatedTab.RELATED) anime.relations
                  else state.similarAnime
                val shownTitleRes =
                  if (relatedTab == DetailsRelatedTab.RELATED) {
                    R.string.details_related_anime_title
                  } else {
                    R.string.details_similar_title
                  }
                if (shownRelations.isEmpty()) {
                  Text(
                    text = stringResource(R.string.details_related_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                      Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                  )
                } else {
                  DetailsRelatedAnimeRow(
                    relations = shownRelations,
                    titleRes = shownTitleRes,
                    onRelationClick = { related ->
                      onOpenRelatedAnime(
                        related.id,
                        "related_poster_${related.id}",
                        related.title,
                        related.coverImageUrl,
                      )
                    },
                  )
                }
              }
            }
          }
        }
      }
    }

    // Stream Failed Dialog with Retry, Title Mapping, and Ad-Free Browser
    // Fallback. 1.0.2: no audio switch any more (dub removed).
    val failedState = streamResolutionState as? StreamResolutionState.Failed
    if (failedState != null && mappingDialogTarget == null) {
      StreamFailedDialog(
        failed = failedState,
        onRetry = {
          viewModel.resolveAndPlay(failedState.episode)
        },
        onOpenMapping = { mappingDialogTarget = failedState },
        onOpenAdFreeBrowser = {
          val query =
            Uri.encode(
              failedState.anime.englishTitle?.takeIf { it.isNotBlank() }
                ?: failedState.anime.romajiTitle
            )
          // The site search of the first playback source, as the
          // ad-free fallback. The base URL is internal routing only;
          // no source name is shown.
          val url = "${StreamingSource.FILMJOO.baseUrl}/?s=$query"
          viewModel.clearResolutionState()
          val failedEpTitle =
            failedState.episode.title.ifBlank {
              context.getString(
                R.string.episode_fallback_title,
                toPersianNumber(failedState.episode.episodeNumber),
              )
            }
          context.startActivity(
            WebViewPlayerActivity.createIntent(
              context = context,
              url = url,
              title = "${failedState.anime.cleanTitle} - $failedEpTitle",
              // 1.0.2: no source name in the UI (internal extra only;
              // this fallback URL is the first source's own site search).
              sourceName = StreamingSource.FILMJOO.persianName,
              referer = StreamingSource.FILMJOO.baseUrl,
            )
          )
        },
        onDismiss = viewModel::clearResolutionState,
      )
    }

    // 1.0.19: the download menu is anchored to the episode row's
    // download button (see DetailsEpisodeCard) — no screen-level
    // dialog any more.

    // 1.0.5: library-status picker (same AlertDialog + radio-row
    // pattern as the other pickers on this screen). The status is saved only
    // on confirm, and the toast comes from the ViewModel result.
    if (statusDialogOpen) {
      val successState = uiState as? DetailsUiState.Success
      WatchlistStatusDialog(
        currentStatus = successState?.watchlistStatus ?: WatchlistStatus.PLANNING,
        onConfirm = { status ->
          statusDialogOpen = false
          // 1.0.6 (#18): confirming the already-current status must not
          // re-save it or re-toast "status changed to X".
          if (status != (successState?.watchlistStatus ?: WatchlistStatus.PLANNING)) {
            viewModel.setWatchlistStatus(status)
          }
        },
        onDismiss = { statusDialogOpen = false },
      )
    }

    // Custom Title Mapping Dialog (persists to Room TitleMappingEntity & retries)
    val mappingFailed = mappingDialogTarget
    if (mappingFailed != null) {
      TitleMappingDialog(
        anime = mappingFailed.anime,
        onSave = { persianTitle, sourceQuery ->
          mappingDialogTarget = null
          viewModel.saveCustomTitleMapping(
            anime = mappingFailed.anime,
            persianTitle = persianTitle,
            sourceQuery = sourceQuery,
            retryEpisode = mappingFailed.episode,
          )
        },
        onDismiss = { mappingDialogTarget = null },
      )
    }

    MehrToastHost(
      state = toastState,
      modifier = Modifier.align(Alignment.TopCenter),
    )
  }
  }
}

@Composable
private fun WatchlistStatusDialog(
  currentStatus: WatchlistStatus,
  onConfirm: (WatchlistStatus) -> Unit,
  onDismiss: () -> Unit,
) {
  var selected by remember(currentStatus) { mutableStateOf(currentStatus) }

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    title = {
      Text(
        text = stringResource(R.string.library_status_dialog_title),
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
      )
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        WatchlistStatus.entries.forEach { status ->
          Row(
            modifier =
              Modifier.fillMaxWidth()
                .selectable(
                  selected = selected == status,
                  onClick = { selected = status },
                  role = Role.RadioButton,
                )
                .minimumInteractiveComponentSize()
                .testTag("watchlist_status_option_${status.name.lowercase()}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            RadioButton(
              selected = selected == status,
              onClick = { selected = status },
            )
            Text(
              text = stringResource(status.labelRes),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = { onConfirm(selected) },
        shape = RoundedCornerShape(100.dp),
        modifier =
          Modifier.minimumInteractiveComponentSize().testTag("watchlist_status_confirm"),
      ) {
        Text(text = stringResource(R.string.action_save))
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("watchlist_status_cancel"),
      ) {
        Text(text = stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun StreamFailedDialog(
  failed: StreamResolutionState.Failed,
  onRetry: () -> Unit,
  onOpenMapping: () -> Unit,
  onOpenAdFreeBrowser: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    title = {
      Text(
        text = stringResource(R.string.stream_error_title),
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
      )
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = failed.message,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
          onClick = onOpenMapping,
          shape = RoundedCornerShape(100.dp),
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("stream_open_mapping_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Edit,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.stream_add_title_mapping))
        }
        OutlinedButton(
          onClick = onOpenAdFreeBrowser,
          shape = RoundedCornerShape(100.dp),
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("stream_open_browser_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Language,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.stream_open_adfree_browser))
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onRetry,
        shape = RoundedCornerShape(100.dp),
        modifier = Modifier.minimumInteractiveComponentSize().testTag("stream_retry_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Refresh,
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(text = stringResource(R.string.action_retry))
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("stream_dismiss_button"),
      ) {
        Text(text = stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun TitleMappingDialog(
  anime: Anime,
  onSave: (persianTitle: String, sourceQuery: String) -> Unit,
  onDismiss: () -> Unit,
) {
  var persianTitle by remember { mutableStateOf("") }
  var sourceQuery by remember {
    mutableStateOf(anime.englishTitle?.takeIf { it.isNotBlank() } ?: anime.romajiTitle)
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    title = {
      Text(
        text = stringResource(R.string.mapping_dialog_title),
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
      )
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
          value = sourceQuery,
          onValueChange = { sourceQuery = it },
          label = { Text(text = stringResource(R.string.mapping_query_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().testTag("mapping_query_input"),
        )
        OutlinedTextField(
          value = persianTitle,
          onValueChange = { persianTitle = it },
          label = { Text(text = stringResource(R.string.mapping_persian_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().testTag("mapping_persian_input"),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = { onSave(persianTitle, sourceQuery) },
        // m-P5: save only when BOTH fields are filled in.
        enabled = sourceQuery.isNotBlank() && persianTitle.isNotBlank(),
        shape = RoundedCornerShape(100.dp),
        modifier = Modifier.minimumInteractiveComponentSize().testTag("mapping_save_button"),
      ) {
        Text(text = stringResource(R.string.action_save))
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("mapping_cancel_button"),
      ) {
        Text(text = stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun DetailsErrorView(
  message: String,
  onBackClick: () -> Unit,
  onRetry: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  Column(
    modifier = modifier.fillMaxSize().padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(24.dp),
  ) {
    IconButton(
      onClick = onBackClick,
      modifier = Modifier.minimumInteractiveComponentSize().testTag("details_error_back_button"),
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
        contentDescription = stringResource(R.string.cd_back),
        tint = MaterialTheme.colorScheme.onBackground,
      )
    }

    Surface(
      modifier =
        Modifier.fillMaxWidth()
          // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
          .glassBackdropBlur(shape = RoundedCornerShape(24.dp)),
      shape = RoundedCornerShape(24.dp),
      color = mehrColors.glassSurface,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.home_error_title),
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.error,
        )
        Text(
          text = message,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
        Button(
          onClick = onRetry,
          shape = RoundedCornerShape(100.dp),
          modifier = Modifier.minimumInteractiveComponentSize().testTag("details_retry_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Refresh,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.size(6.dp))
          Text(text = stringResource(R.string.action_retry))
        }
      }
    }
  }
}

@Composable
private fun DetailsEpisodesEmptyCard(
  isRescuing: Boolean = false,
  rescueFailed: Boolean = false,
  onRetry: () -> Unit = {},
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(20.dp)),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.4f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // fix254: seed-only / hollow pages say what is really
      // happening — still checking, or the load failed with
      // a retry — instead of «nothing published». Title and
      // poster stay exactly as they were.
      if (isRescuing) {
        CircularProgressIndicator(
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(34.dp),
        )
      } else {
        Icon(
          imageVector = Icons.Outlined.MovieFilter,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(34.dp),
        )
      }
      Text(
        text =
          stringResource(
            when {
              isRescuing -> R.string.details_refresh_checking
              rescueFailed -> R.string.details_load_failed
              else -> R.string.details_episodes_empty
            }
          ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      if (rescueFailed && !isRescuing) {
        Button(onClick = onRetry) {
          Text(text = stringResource(R.string.action_retry))
        }
      }
    }
  }
}
