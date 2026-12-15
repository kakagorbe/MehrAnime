package com.example.ui.details.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.annotation.StringRes
import com.example.R
import com.example.domain.model.AnimeCharacter
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.DownloadItem
import com.example.domain.model.DownloadStatus
import com.example.domain.model.Episode
import com.example.domain.model.NextAiringInfo
import com.example.domain.model.RelatedAnime
import com.example.ui.details.DetailsRelatedTab
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.EpisodeProgress
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.details.DownloadQualityChoice
import com.example.ui.details.SeasonTabOption
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.diagonalGlassShimmer
import com.example.ui.home.components.neonEdgeGlow
import com.example.ui.components.PosterImage
import com.example.ui.home.components.rememberNeonPulseAlpha
import com.example.ui.home.components.tilt3DCard
import com.example.ui.home.components.toPersianNumber
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.theme.CutCornerShape
import com.example.ui.theme.EpisodeCardStyle
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.LocalMehrThemeMode
import com.example.ui.theme.LocalMehrThemeStyle
import com.example.ui.theme.isMangaTheme
import com.example.ui.theme.isNeonTheme
import com.example.ui.theme.mangaHardShadow
import com.example.ui.theme.primaryButtonGlow
import com.example.ui.theme.primaryButtonShape
import com.example.ui.theme.themeTexture
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun DetailsActionSection(
  isInWatchlist: Boolean,
  continueProgress: ContinueWatchingProgress?,
  onPlayClick: () -> Unit,
  onToggleWatchlist: () -> Unit,
  onShareClick: () -> Unit,
  modifier: Modifier = Modifier,
  // 1.0.17: adult titles never go to the Library — the watchlist button
  // is hidden for them (their ids are filtered out of Home/Library too).
  showWatchlistButton: Boolean = true,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.20 (Neon/Manga/Royal): the play button takes the per-theme
  // shape/glow/shadow — Neon 10px chamfer + cyan glow, Manga 3px
  // radius + 3px 3px 0 #e62e2e hard shadow + 1.6px #0d0d0d border,
  // Royal / Emerald Cinema emerald glow. See ThemeOverlays.kt.
  val themeMode = LocalMehrThemeMode.current
  val isManga = themeMode == AppThemeMode.MANGA
  val playShape = primaryButtonShape(themeMode)

  Column(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Button(
        onClick = onPlayClick,
        shape = playShape,
        border =
          if (isManga) BorderStroke(1.6.dp, MaterialTheme.colorScheme.onPrimary)
          else null,
        modifier =
          Modifier.weight(1f)
            .minimumInteractiveComponentSize()
            .heightIn(min = 50.dp)
            .testTag("details_play_button")
            .primaryButtonGlow(themeMode, playShape)
            .then(
              if (isManga) Modifier.mangaHardShadow(playShape) else Modifier
            ),
        colors =
          ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
          ),
      ) {
        Icon(
          imageVector = Icons.Rounded.PlayArrow,
          contentDescription = null,
          modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
          text =
            if (continueProgress != null) {
              stringResource(
                R.string.details_resume_episode,
                toPersianNumber(continueProgress.episodeNumber),
              )
            } else {
              stringResource(R.string.details_play)
            },
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          maxLines = 1,
        )
      }

      if (showWatchlistButton) {
        // 1.0.66 (Amin picked sample 1 "classic round"): icon-only
        // circular watchlist button, same 50dp glass circle as the
        // share button next to it. Hollow bookmark when not saved,
        // filled (primary) bookmark when saved. Tap spins the icon
        // 360° and flashes a check mid-spin, both directions; the
        // toggle itself is unchanged.
        val watchlistRotation = remember { Animatable(0f) }
        var watchlistSpinning by remember { mutableStateOf(false) }
        LaunchedEffect(watchlistSpinning) {
          if (watchlistSpinning) {
            watchlistRotation.animateTo(
              targetValue = 360f,
              animationSpec = tween(durationMillis = 640, easing = FastOutSlowInEasing),
            )
            watchlistRotation.snapTo(0f)
            watchlistSpinning = false
          }
        }
        val watchlistRotationValue = watchlistRotation.value
        val showWatchlistCheck =
          watchlistSpinning && watchlistRotationValue in 90f..270f
        Surface(
          shape = CircleShape,
          color = mehrColors.glassSurface,
          border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.55f)),
          modifier = Modifier.size(50.dp),
        ) {
          IconButton(
            onClick = {
              onToggleWatchlist()
              if (!watchlistSpinning) watchlistSpinning = true
            },
            modifier =
              Modifier.minimumInteractiveComponentSize().testTag("details_watchlist_button"),
          ) {
            Icon(
              imageVector =
                when {
                  showWatchlistCheck -> Icons.Rounded.Check
                  isInWatchlist -> Icons.Filled.Bookmark
                  else -> Icons.Outlined.Bookmark
                },
              contentDescription =
                stringResource(
                  if (isInWatchlist) R.string.details_remove_watchlist
                  else R.string.details_add_watchlist,
                ),
              tint =
                if (isInWatchlist) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
              modifier =
                Modifier.size(24.dp).graphicsLayer { rotationZ = watchlistRotationValue },
            )
          }
        }
      }

      Surface(
        shape = CircleShape,
        color = mehrColors.glassSurface,
        border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.55f)),
        modifier = Modifier.size(50.dp),
      ) {
        IconButton(
          onClick = onShareClick,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("details_share_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Share,
            contentDescription = stringResource(R.string.cd_share_anime),
            tint = MaterialTheme.colorScheme.primary,
          )
        }
      }
    }
  }
}

@Composable
fun DetailsSynopsisCard(
  description: String?,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  var isExpanded by remember { mutableStateOf(false) }
  var hasOverflow by remember { mutableStateOf(false) }
  val displayText = description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.details_synopsis_empty)

  Surface(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.4f)),
  ) {
    Column(
      // 1.0.37 (crash fix): no animateContentSize() here — it is a
      // lookahead-based size animation inside the details LazyColumn,
      // same crash family as the shared-element one
      // (IllegalStateException: Placement happened before lookahead).
      // Expanding the synopsis now jumps instantly instead of animating.
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = stringResource(R.string.details_synopsis_title),
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
      )

      Text(
        text = displayText,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = if (isExpanded) Int.MAX_VALUE else 3,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { result ->
          if (!isExpanded) {
            hasOverflow = result.hasVisualOverflow
          }
        },
      )

      if (hasOverflow || isExpanded) {
        TextButton(
          onClick = { isExpanded = !isExpanded },
          contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
          modifier = Modifier.align(Alignment.End).minimumInteractiveComponentSize().testTag("details_synopsis_toggle"),
        ) {
          Text(
            text =
              if (isExpanded) stringResource(R.string.details_read_less)
              else stringResource(R.string.details_read_more),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }
    }
  }
}

@Composable
fun DetailsSeasonTabsRow(
  seasons: List<SeasonTabOption>,
  selectedSeasonAnimeId: Int,
  onSelectSeason: (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (seasons.isEmpty()) return
  val seasonRowState = rememberLazyListState()
  val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = seasonRowState)

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    HomeSectionHeader(
      title = stringResource(R.string.details_seasons_title),
      showSeeAll = false,
    )

    LazyRow(
      state = seasonRowState,
      flingBehavior = snapFlingBehavior,
      modifier = Modifier.fillMaxWidth().testTag("details_seasons_row"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      items(items = seasons, key = { it.animeId }) { season ->
        val selected = season.animeId == selectedSeasonAnimeId
        val seasonLabel =
          when (season.seasonIndex) {
            0 -> stringResource(R.string.details_season_first)
            1 -> stringResource(R.string.details_season_second)
            2 -> stringResource(R.string.details_season_third)
            else -> stringResource(R.string.details_season_nth, toPersianNumber(season.seasonIndex + 1))
          }
        SeasonPill(
          label = seasonLabel,
          subtitle = season.subtitle,
          selected = selected,
          onClick = { onSelectSeason(season.animeId) },
          testTag = "season_tab_${season.animeId}",
        )
      }
    }
  }
}

/**
 * 1.0.29: in-page season selector — one chip per season of THIS anime
 * (فصل ۱، فصل ۲…), under the hero. The row is a horizontally scrolling
 * [LazyRow] that never wraps, so a 21-season title (Shippuden) stays
 * one short row. Shown only when the title has more than one season
 * (the caller gates on `seasons.size > 1`); tapping a chip selects
 * that season in the ViewModel and the episode list below switches
 * to it. No section header: the chips label themselves, and the
 * cross-anime tabs row above keeps the only "فصل‌ها" header.
 */
@Composable
fun DetailsSeasonChipsRow(
  seasons: List<Int>,
  selectedSeason: Int?,
  onSelectSeason: (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (seasons.isEmpty()) return
  val chipsRowState = rememberLazyListState()
  val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = chipsRowState)

  LazyRow(
    state = chipsRowState,
    flingBehavior = snapFlingBehavior,
    modifier = modifier.fillMaxWidth().testTag("details_season_chips_row"),
    contentPadding = PaddingValues(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    items(items = seasons, key = { it }) { seasonNumber ->
      SeasonPill(
        label = seasonChipLabel(seasonNumber),
        subtitle = null,
        selected = seasonNumber == selectedSeason,
        onClick = { onSelectSeason(seasonNumber) },
        testTag = "season_chip_$seasonNumber",
      )
    }
  }
}

/**
 * 1.0.29: chip label — فصل اول / دوم / سوم / فصل N (Persian digits).
 * Same strings as the old per-group season headers, so no new string
 * resources are needed.
 */
@Composable
private fun seasonChipLabel(seasonNumber: Int): String =
  when (seasonNumber) {
    1 -> stringResource(R.string.details_season_first)
    2 -> stringResource(R.string.details_season_second)
    3 -> stringResource(R.string.details_season_third)
    else -> stringResource(R.string.details_season_nth, toPersianNumber(seasonNumber))
  }

/**
 * 1.0.29: the shared season pill — the same shape/colours the
 * cross-anime tabs row always had (selected = primary fill; Neon 10px
 * chamfer + glow when active; Manga 2px hard shadow when active),
 * now used by both [DetailsSeasonTabsRow] and
 * [DetailsSeasonChipsRow]. The optional subtitle is the season's own
 * title on the tabs row; the in-page chips carry no subtitle.
 */
@Composable
private fun SeasonPill(
  label: String,
  subtitle: String?,
  selected: Boolean,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
) {
  val pulseAlpha = rememberNeonPulseAlpha(minAlpha = 0.5f, maxAlpha = 0.9f)
  val isManga = isMangaTheme()
  // 1.0.20: the ACTIVE segment takes the Neon 10px chamfer;
  // in Manga it takes the 2px 2px 0 #e62e2e hard shadow.
  // (The shadow must sit BEFORE .clip() below, or the offset
  // part is clipped away.)
  val pillShape =
    if (selected && isNeonTheme()) CutCornerShape(10.dp)
    else RoundedCornerShape(100.dp)
  val containerColor by
    animateColorAsState(
      targetValue =
        if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceContainerLow,
      animationSpec = spring(),
      label = "season_tab_bg",
    )
  val textColor by
    animateColorAsState(
      targetValue =
        if (selected) MaterialTheme.colorScheme.onPrimary
        else MaterialTheme.colorScheme.onSurfaceVariant,
      animationSpec = spring(),
      label = "season_tab_text",
    )

  Surface(
    modifier =
      modifier
        .minimumInteractiveComponentSize()
        .then(
          if (selected && isManga) {
            Modifier.mangaHardShadow(pillShape, offset = 2.dp)
          } else {
            Modifier
          }
        )
        .clip(pillShape)
        .then(
          if (selected) {
            Modifier.neonEdgeGlow(
              shape = pillShape,
              enabled = true,
              pulseAlpha = pulseAlpha,
            )
          } else {
            Modifier
          }
        )
        .clickable(onClick = onClick)
        .testTag(testTag),
    shape = pillShape,
    color = containerColor,
    border =
      if (selected) null
      else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Box(
      modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
      contentAlignment = Alignment.Center,
    ) {
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Text(
          text = label,
          style =
            MaterialTheme.typography.labelLarge.copy(
              fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            ),
          color = textColor,
          maxLines = 1,
        )
        // M-P1: show the season's own subtitle (its title) under the label.
        subtitle?.takeIf { it.isNotBlank() }?.let { subtitleText ->
          Text(
            text = subtitleText,
            style = MaterialTheme.typography.labelSmall,
            color = textColor.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
fun DetailsEpisodeCard(
  episode: Episode,
  /** Effective season of this row, for a unique report test tag. 1.0.2. */
  rowSeasonNumber: Int? = null,
  durationMinutes: Int?,
  /**
   * 1.0.12: the anime poster/backdrop, used as the thumbnail of every
   * row — no source sends per-episode stills (Episode.thumbnailUrl is
   * never filled by any data mapper), so no per-episode image is
   * invented.
   */
  coverImageUrl: String? = null,
  downloadItem: DownloadItem? = null,
  /** Per-episode progress (null = never played). 1.0.2. */
  progress: EpisodeProgress? = null,
  /** True while this episode's links are resolving — small inline spinner, no modal. 1.0.2. */
  isResolving: Boolean = false,
  /** True after this episode's broken link was already reported. 1.0.2. */
  isReportDisabled: Boolean = false,
  onPlayEpisode: () -> Unit,
  onDownloadEpisode: () -> Unit,
  /**
   * 1.0.19: the anchored download menu's choice — non-null only for the
   * episode whose qualities were just resolved. The menu is rendered
   * inside this row, anchored to its download button.
   */
  downloadMenuChoice: DownloadQualityChoice? = null,
  onDownloadMenuDismiss: () -> Unit = {},
  /** In-app download with the quality picked in the menu. */
  onDownloadMenuConfirm: (String) -> Unit = {},
  /** Send the picked quality's link to ADM. */
  onDownloadMenuSendToAdm: (String) -> Unit = {},
  onReportBrokenLink: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.13 (Phase 3): the episode card is per-theme now — ticket
  // (Royal / Emerald Cinema), clipped + glow (Crimson / Neon),
  // glass (Violet / Glass), sticker (Manga). Only the card's
  // framing changes; the play/download/report behaviour is the same.
  val themeStyle = LocalMehrThemeStyle.current
  val cardShape = themeStyle.episodeCardShape
  val cardBorder =
    when (themeStyle.episodeCardStyle) {
      EpisodeCardStyle.TICKET -> BorderStroke(1.dp, mehrColors.goldAccent.copy(alpha = 0.6f))
      EpisodeCardStyle.CLIPPED ->
        BorderStroke(
          1.dp,
          (themeStyle.glowColor ?: MaterialTheme.colorScheme.primary).copy(alpha = 0.8f),
        )
      EpisodeCardStyle.GLASS -> BorderStroke(1.dp, Color.White.copy(alpha = 0.28f))
      EpisodeCardStyle.STICKER -> BorderStroke(1.6.dp, Color.White)
      EpisodeCardStyle.STANDARD -> BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.36f))
    }
  // 1.0.2: "ادامه پخش + X٪" / "دیده شده" for this episode. Completed
  // = >= 85% (EpisodeProgress.WATCHED_THRESHOLD_PERCENT, 1.0.5 —
  // read-time only, the stored position is never rewritten).
  val progressFraction = progress?.progressFraction ?: 0f

  Surface(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .minimumInteractiveComponentSize()
        .themeTexture(themeStyle)
        // Manga sticker: red-tinted shadow under the card.
        .then(
          if (themeStyle.episodeCardStyle == EpisodeCardStyle.STICKER) {
            Modifier.shadow(
              elevation = 6.dp,
              shape = cardShape,
              spotColor = Color(0xFFE62E2E),
              ambientColor = Color(0xFFE62E2E),
            )
          } else {
            Modifier
          }
        )
        .clip(cardShape)
        // M-P4: un-aired episodes are not tappable at all. Row tap =
        // play (no per-row play button any more, 1.0.12).
        .clickable(enabled = episode.isAired && !isResolving, onClick = onPlayEpisode)
        .testTag("episode_card_${episode.episodeNumber}"),
    shape = cardShape,
    color = mehrColors.glassSurface,
    border = cardBorder,
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // 1.0.13: ticket stub — the big episode number on its own
      // stub, separated by a perforated divider with punched notches
      // at the card's top/bottom edges (Royal / Emerald Cinema).
      // The divider's circles are drawn 12dp outside the 60dp row
      // content, exactly on the card's edges (the row padding).
      if (themeStyle.episodeCardStyle == EpisodeCardStyle.TICKET) {
        Box(
          modifier = Modifier.width(56.dp).height(60.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = toPersianNumber(episode.episodeNumber),
            style = MaterialTheme.typography.titleLarge,
            color = mehrColors.goldAccent,
            maxLines = 1,
          )
        }
        // 1.0.13 fix: MaterialTheme.colorScheme is @Composable — it cannot
        // be read inside drawBehind (DrawScope). Read it here instead.
        val notchColor = MaterialTheme.colorScheme.background
        Box(
          modifier =
            Modifier.width(1.dp)
              .height(60.dp)
              .drawBehind {
                drawLine(
                  color = mehrColors.goldAccent.copy(alpha = 0.55f),
                  start = Offset(size.width / 2f, 0f),
                  end = Offset(size.width / 2f, size.height),
                  strokeWidth = 1.5f,
                  pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f), 0f),
                )
                // Punched notches on the card's edges (row padding = 12dp).
                val notchR = 6.dp.toPx()
                drawCircle(
                  color = notchColor,
                  radius = notchR,
                  center = Offset(size.width / 2f, -12.dp.toPx()),
                )
                drawCircle(
                  color = notchColor,
                  radius = notchR,
                  center = Offset(size.width / 2f, size.height + 12.dp.toPx()),
                )
              }
        )
      }

      // 1.0.12: visual list — a 104x60 thumbnail (the anime poster, no
      // per-episode stills exist) with the duration badge overlaid and
      // a 4px gold progress strip on an episode with progress.
      Box(
        modifier =
          Modifier.size(width = 104.dp, height = 60.dp)
            .clip(themeStyle.posterShape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        contentAlignment = Alignment.Center,
      ) {
        PosterImage(
          candidates = listOf(episode.thumbnailUrl ?: coverImageUrl),
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier.fillMaxSize(),
        )
        if (isResolving) {
          // 1.0.2: while resolving, a small spinner overlays the
          // thumbnail (the old full-screen "resolving" modal is gone,
          // and there is no per-row play button to replace any more).
          Box(
            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center,
          ) {
            CircularProgressIndicator(
              modifier =
                Modifier.size(24.dp)
                  .testTag("episode_resolving_${episode.episodeNumber}"),
              strokeWidth = 2.5.dp,
              color = Color.White,
            )
          }
        } else {
          // Duration badge (white on translucent black), above the
          // progress strip. Whole minutes only — the sources never
          // send seconds, so the seconds are honestly ":۰۰".
          if (durationMinutes != null) {
            Surface(
              shape = RoundedCornerShape(6.dp),
              color = Color.Black.copy(alpha = 0.65f),
              modifier = Modifier.align(Alignment.BottomStart).padding(start = 4.dp, bottom = 8.dp),
            ) {
              Text(
                text = toPersianDigitsString("$durationMinutes:00"),
                style =
                  MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
              )
            }
          }
          // Gold progress strip (4px) at the thumbnail's bottom edge.
          if (progressFraction > 0f) {
            Box(
              modifier =
                Modifier.align(Alignment.BottomCenter)
                  .fillMaxWidth()
                  .height(4.dp)
                  .background(Color.Black.copy(alpha = 0.35f)),
            ) {
              Box(
                modifier =
                  Modifier.fillMaxWidth(progressFraction.coerceIn(0f, 1f))
                    .height(4.dp)
                    .background(mehrColors.goldAccent),
              )
            }
          }
        }
      }

      // Episode name + size + watch state.
      val resolvedEpisodeTitle =
        episode.title.ifBlank {
          stringResource(R.string.episode_fallback_title, toPersianNumber(episode.episodeNumber))
        }
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = resolvedEpisodeTitle,
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        // File size when the source reports one (Animex + Filmjoo);
        // Bolbol Jan reports none — the line is hidden, never guessed.
        episode.fileSizeBytes?.takeIf { it > 0L }?.let { bytes ->
          Text(
            text = formatFileSize(bytes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
          )
        }
        // Watch state: watched / watching / not watched / coming soon.
        // 1.0.12: the "last watched episode" chip is gone from this row
        // (it lives as the badge above the title now) and the
        // "زبان اصلی" chip is gone too — the audio language is shown in
        // the player once the file's own audio tracks are known (1.0.11).
        val (stateText, stateColor) =
          when {
            !episode.isAired ->
              stringResource(R.string.details_not_aired) to
                MaterialTheme.colorScheme.onSurfaceVariant
            progress == null || progressFraction <= 0f ->
              stringResource(R.string.details_episode_not_watched) to
                MaterialTheme.colorScheme.onSurfaceVariant
            progress.isCompleted ->
              stringResource(R.string.details_episode_watched_state) to
                MaterialTheme.colorScheme.primary
            else ->
              stringResource(
                R.string.details_episode_watching_state,
                toPersianNumber((progressFraction * 100f).roundToInt()),
              ) to mehrColors.goldAccent
          }
        Text(
          text = stateText,
          style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
          color = stateColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      // Download + report actions (36dp, same style). The report flag
      // keeps the broken-link feature reachable — the sample has no
      // per-row report button, but the feature must not disappear.
      Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        // 1.0.2: report a broken link for episodes that will not play.
        // No source name is shown; it is only stored internally.
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = Color.Transparent,
          modifier =
            Modifier.size(36.dp)
              .clip(RoundedCornerShape(10.dp))
              .clickable(
                enabled = episode.isAired && !isReportDisabled,
                onClick = onReportBrokenLink,
              )
              .testTag(
                "episode_report_s${rowSeasonNumber ?: episode.seasonNumber ?: 0}_ep_${episode.episodeNumber}"
              ),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              // 1.0.3: after a report the flag becomes a full-tint check,
              // so the user can see the report went through (the toast
              // alone was too easy to miss).
              imageVector =
                if (isReportDisabled) Icons.Rounded.CheckCircle else Icons.Rounded.Flag,
              contentDescription = stringResource(R.string.details_report_broken_link),
              tint =
                if (isReportDisabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(20.dp),
            )
          }
        }

        // 1.0.19: the download button is the menu's anchor — the
        // DropdownMenu below positions itself against this Box, flips
        // above the button when there is no room below, and dismisses
        // on an outside tap or back press.
        // 1.0.67: start animation (approved "after" sample) — armed by
        // the menu confirm tap and fired when the download actually
        // starts (status becomes DOWNLOADING). Armed by the tap, not
        // by a bare status transition, so scrolling the row away and
        // back mid-download never replays the spin.
        var downloadStartPending by remember { mutableStateOf(false) }
        val downloadRotation = remember { Animatable(0f) }
        var downloadSpinning by remember { mutableStateOf(false) }
        LaunchedEffect(downloadItem?.status) {
          if (downloadItem?.status == DownloadStatus.DOWNLOADING && downloadStartPending) {
            downloadStartPending = false
            if (!downloadSpinning) downloadSpinning = true
          }
        }
        LaunchedEffect(downloadSpinning) {
          if (downloadSpinning) {
            downloadRotation.animateTo(
              targetValue = 360f,
              animationSpec = tween(durationMillis = 640, easing = FastOutSlowInEasing),
            )
            downloadRotation.snapTo(0f)
            downloadSpinning = false
          }
        }
        val downloadRotationValue = downloadRotation.value
        val showDownloadStartCheck =
          downloadSpinning && downloadRotationValue in 90f..270f
        Box {
          Surface(
            shape = RoundedCornerShape(10.dp),
            color =
              if (downloadItem?.status == DownloadStatus.COMPLETED)
                MaterialTheme.colorScheme.primary
              else Color.Transparent,
            modifier =
              Modifier.size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                // 1.0.29: un-aired ("به‌زودی") rows cannot download —
                // the row tap is gated the same way; without this the
                // button would attempt a resolve that can only fail.
                .clickable(enabled = episode.isAired, onClick = onDownloadEpisode)
                .testTag("episode_download_${episode.episodeNumber}"),
          ) {
            Box(contentAlignment = Alignment.Center) {
              when (downloadItem?.status) {
                DownloadStatus.COMPLETED -> {
                  Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = stringResource(R.string.cd_episode_downloaded),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(20.dp),
                  )
                }
                DownloadStatus.DOWNLOADING -> {
                  // 1.0.67: while the start spin runs, the icon itself
                  // spins and flashes a green check mid-spin; after
                  // that the real progress ring wraps the button
                  // (determinate, from downloadItem.progressPercent).
                  if (downloadSpinning) {
                    Icon(
                      imageVector =
                        if (showDownloadStartCheck) Icons.Rounded.Check
                        else Icons.Outlined.FileDownload,
                      contentDescription = stringResource(R.string.cd_download_episode),
                      tint = MaterialTheme.colorScheme.primary,
                      modifier =
                        Modifier.size(20.dp).graphicsLayer { rotationZ = downloadRotationValue },
                    )
                  } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(32.dp)) {
                      CircularProgressIndicator(
                        progress = { (downloadItem.progressPercent.coerceIn(0, 100) / 100f) },
                        modifier = Modifier.size(32.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                      )
                    }
                  }
                }
                DownloadStatus.PAUSED -> {
                  Icon(
                    imageVector = Icons.Rounded.PauseCircle,
                    contentDescription = stringResource(R.string.cd_episode_download_paused),
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                    modifier = Modifier.size(20.dp),
                  )
                }
                DownloadStatus.FAILED -> {
                  Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = stringResource(R.string.downloads_status_failed),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                  )
                }
                DownloadStatus.QUEUED -> {
                  Icon(
                    imageVector = Icons.Outlined.Schedule,
                    contentDescription = stringResource(R.string.cd_episode_download_queued),
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                    modifier = Modifier.size(20.dp),
                  )
                }
                null -> {
                  Icon(
                    imageVector = Icons.Outlined.FileDownload,
                    contentDescription = stringResource(R.string.cd_download_episode),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
            }
          }
          EpisodeDownloadMenu(
            choice = downloadMenuChoice,
            onDismiss = onDownloadMenuDismiss,
            // 1.0.67: arm the start animation — only the in-app
            // confirm starts a download (ADM sends the link out, so
            // it never arms the spin).
            onConfirm = { quality ->
              downloadStartPending = true
              onDownloadMenuConfirm(quality)
            },
            onSendToAdm = onDownloadMenuSendToAdm,
          )
        }
      }
    }
  }
}

/** ADM's brand accent for the menu's ADM row — fixed across themes, like the sample. */
private val AdmOrange = Color(0xFFFF8A00)

/**
 * 1.0.19: the small download menu anchored to an episode row's download
 * button (sample 5, chosen by Amin). Two sections: quality (gold radio
 * rows — only qualities that actually exist for this episode) and
 * download method (ADM in orange, in-app download in the theme accent).
 * The header shows the episode title and the currently selected quality
 * (it updates live as quality rows are tapped; a method row confirms
 * with that quality). [DropdownMenu] handles the anchoring (below the
 * button, flipping above when there is no room), outside-tap and
 * back-press dismissal; the menu is 280dp wide and scrolls if its
 * content ever exceeds the available height.
 *
 * Per-quality file sizes are deliberately NOT shown: no source reports
 * a size per quality ([com.example.data.remote.streaming.StreamLink]
 * has no size field), so showing one would be invented data.
 */
@Composable
private fun EpisodeDownloadMenu(
  choice: DownloadQualityChoice?,
  onDismiss: () -> Unit,
  onConfirm: (String) -> Unit,
  onSendToAdm: (String) -> Unit,
) {
  // The selected quality is local to the menu: tapping a quality row
  // only updates the header chip until a method row confirms it.
  var selected by remember(choice) { mutableStateOf(choice?.selectedQuality.orEmpty()) }
  val mehrColors = LocalMehrColors.current

  DropdownMenu(
    expanded = choice != null,
    onDismissRequest = onDismiss,
    modifier = Modifier.width(280.dp).testTag("download_menu"),
  ) {
    val current = choice ?: return@DropdownMenu
    // Header: episode title + the currently selected quality.
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text =
          current.episode.title.ifBlank {
            stringResource(
              R.string.episode_fallback_title,
              toPersianNumber(current.episode.episodeNumber),
            )
          },
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Surface(
        shape = RoundedCornerShape(100.dp),
        color = mehrColors.goldAccent.copy(alpha = 0.15f),
      ) {
        Text(
          text = selected,
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
          color = mehrColors.goldAccent,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
      }
    }
    Text(
      text = stringResource(R.string.details_download_quality_title),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
    current.qualities.forEach { quality ->
      Row(
        modifier =
          Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .selectable(
              selected = selected == quality,
              onClick = { selected = quality },
              role = Role.RadioButton,
            )
            .minimumInteractiveComponentSize()
            .testTag("download_quality_option_$quality"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        RadioButton(
          selected = selected == quality,
          onClick = { selected = quality },
          colors =
            RadioButtonDefaults.colors(
              selectedColor = mehrColors.goldAccent,
              unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
        Text(
          text = quality,
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
    }
    HorizontalDivider(
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
      color = MaterialTheme.colorScheme.outlineVariant,
    )
    Text(
      text = stringResource(R.string.details_download_menu_method_title),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
    // 1.0.15: ADM — the picked quality's link goes to ADM instead of
    // the in-app downloader (fresh resolve at tap time; the screen
    // falls back to the in-app download when ADM is missing).
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp)
          .clickable(onClick = { onSendToAdm(selected) })
          .minimumInteractiveComponentSize()
          .testTag("download_menu_method_adm"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.FileDownload,
        contentDescription = null,
        tint = AdmOrange,
        modifier = Modifier.size(20.dp),
      )
      Column {
        Text(
          text = "ADM",
          style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = stringResource(R.string.download_send_to_adm),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp)
          .clickable(onClick = { onConfirm(selected) })
          .minimumInteractiveComponentSize()
          .testTag("download_menu_method_internal"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.FileDownload,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp),
      )
      Column {
        Text(
          text = stringResource(R.string.details_download_menu_internal_title),
          style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = stringResource(R.string.details_download_menu_internal_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

/**
 * 1.0.12: file size as "حجم N مگ" / "N گیگ" for the episode row. One
 * decimal, Persian digits with "٫" as the decimal separator. The caller
 * only shows the line when the size is known (> 0), so this assumes a
 * positive size.
 */
@Composable
private fun formatFileSize(bytes: Long): String {
  val oneDecimal: (Double) -> String = { value ->
    toPersianDigitsString(
      String.format(java.util.Locale.US, "%.1f", value).replace('.', '٫')
    )
  }
  return when {
    bytes >= 1024L * 1024L * 1024L ->
      stringResource(
        R.string.details_episode_size_gb,
        oneDecimal(bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)),
      )
    bytes >= 1024L * 1024L ->
      stringResource(
        R.string.details_episode_size_mb,
        oneDecimal(bytes.toDouble() / (1024.0 * 1024.0)),
      )
    bytes >= 1024L ->
      stringResource(
        R.string.details_episode_size_kb,
        oneDecimal(bytes.toDouble() / 1024.0),
      )
    else -> stringResource(R.string.details_episode_size_b, toPersianNumber(bytes.toInt()))
  }
}

/**
 * 1.0.12: "continue watching" banner above the episode list (Sample 1).
 * Shown only while this anime has an episode in progress — the caller
 * hides it otherwise. Tapping resumes that episode.
 */
@Composable
fun DetailsContinueBanner(
  continueProgress: ContinueWatchingProgress,
  durationMinutes: Int?,
  onContinueClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val progressFraction = continueProgress.progressFraction.coerceIn(0f, 1f)
  val percent = (progressFraction * 100f).roundToInt()
  // Remaining minutes: from the saved position when the player stored
  // real durations, else from the anime's per-episode minutes.
  val remainingMinutes: Int? =
    when {
      continueProgress.durationMs > 0L && continueProgress.positionMs >= 0L ->
        ((continueProgress.durationMs - continueProgress.positionMs)
            .coerceAtLeast(0L) / 60_000L)
          .toInt()
      durationMinutes != null ->
        (durationMinutes * (1f - progressFraction)).roundToInt().coerceAtLeast(0)
      else -> null
    }
  val subtitle =
    if (remainingMinutes != null) {
      stringResource(
        R.string.details_continue_banner_subtitle,
        toPersianNumber(percent),
        toPersianNumber(remainingMinutes),
      )
    } else {
      stringResource(
        R.string.details_continue_banner_subtitle_percent,
        toPersianNumber(percent),
      )
    }
  // Colours are the sample's exact gradient (dark green → gold-brown);
  // the play button and the progress bar use the theme accent / gold.
  Box(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .clip(RoundedCornerShape(16.dp))
        .background(
          Brush.horizontalGradient(
            listOf(
              Color(0xFF0E3527),
              Color(0xFF123C2A),
              Color(0xFF3D2C10),
            )
          )
        )
        .clickable(onClick = onContinueClick)
        .testTag("details_continue_banner"),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Surface(
          shape = CircleShape,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(40.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Rounded.PlayArrow,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.size(22.dp),
            )
          }
        }
        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Text(
            text =
              stringResource(
                R.string.details_continue_banner_title,
                toPersianNumber(continueProgress.episodeNumber),
              ),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = Color.White,
          )
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.8f),
          )
        }
      }
      // 5px gold progress bar.
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .height(5.dp)
            .clip(RoundedCornerShape(100.dp))
            .background(Color.White.copy(alpha = 0.15f)),
      ) {
        Box(
          modifier =
            Modifier.fillMaxWidth(progressFraction)
              .height(5.dp)
              .clip(RoundedCornerShape(100.dp))
              .background(mehrColors.goldAccent),
        )
      }
    }
  }
}

/**
 * 1.0.34: the Related/Similar segmented switch above the card row —
 * two pills in one row ("مرتبط‌ها" | "پیشنهادی شبیه"), same pill style
 * as the season chips (primary background when selected). Both tabs
 * are always shown once the section is visible, even when one tab's
 * list is empty — tapping it shows the honest empty line, never a
 * fake list.
 */
@Composable
fun DetailsRelatedTabSwitch(
  selected: DetailsRelatedTab,
  onSelect: (DetailsRelatedTab) -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    for (tab in DetailsRelatedTab.entries) {
      val isSelected = tab == selected
      val containerColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceContainerLow,
          animationSpec = spring(),
          label = "related_tab_bg",
        )
      val textColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurface,
          animationSpec = spring(),
          label = "related_tab_text",
        )
      Surface(
        onClick = { onSelect(tab) },
        shape = RoundedCornerShape(100.dp),
        color = containerColor,
        modifier =
          Modifier.weight(1f)
            .testTag("details_related_tab_${tab.name.lowercase()}"),
      ) {
        Text(
          text =
            stringResource(
              if (tab == DetailsRelatedTab.RELATED) R.string.related_titles
              else R.string.details_similar_title,
            ),
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          color = textColor,
          textAlign = TextAlign.Center,
          maxLines = 1,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
        )
      }
    }
  }
}

@Composable
fun DetailsRelatedAnimeRow(
  relations: List<RelatedAnime>,
  onRelationClick: (RelatedAnime) -> Unit,
  modifier: Modifier = Modifier,
  // 1.0.34: the section header follows the selected tab (Related vs
  // Similar) — same cards, same row, only the title changes.
  @StringRes titleRes: Int = R.string.details_related_anime_title,
) {
  if (relations.isEmpty()) return
  val mehrColors = LocalMehrColors.current
  val relatedRowState = rememberLazyListState()
  val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = relatedRowState)

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    HomeSectionHeader(
      title = stringResource(titleRes),
      showSeeAll = false,
    )

    LazyRow(
      state = relatedRowState,
      flingBehavior = snapFlingBehavior,
      modifier = Modifier.fillMaxWidth().testTag("details_related_anime_row"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      items(items = relations.distinctBy { it.id }, key = { it.id }) { related ->
        val cardShape = RoundedCornerShape(16.dp)
        val cardInteraction = remember { MutableInteractionSource() }
        Column(
          modifier =
            Modifier.width(118.dp)
              .tilt3DCard(
                shape = cardShape,
                interactionSource = cardInteraction,
              )
              .clip(cardShape)
              .clickable(
                interactionSource = cardInteraction,
                indication = null,
                onClick = { onRelationClick(related) },
              )
              .testTag("related_anime_card_${related.id}"),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Surface(
            modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f),
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.35f)),
          ) {
            Box(modifier = Modifier.fillMaxWidth()) {
              PosterImage(
                candidates = listOf(related.coverImageUrl),
                contentDescription = related.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
              )
              Box(
                modifier =
                  Modifier.matchParentSize()
                    .align(Alignment.BottomCenter)
                    .background(
                      Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.50f))
                      )
                    ),
              )
              Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                shape = RoundedCornerShape(100.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                border =
                  BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
              ) {
                Text(
                  text = stringResource(related.relationLabelRes),
                  style =
                    MaterialTheme.typography.labelSmall.copy(
                      fontSize = 10.sp,
                      fontWeight = FontWeight.Bold,
                    ),
                  color = MaterialTheme.colorScheme.primary,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
              }
            }
          }

          Text(
            text = related.title,
            style =
              MaterialTheme.typography.titleSmall.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Bold,
              ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )

          val subText =
            related.seasonYear?.let { toPersianNumber(it) }
              ?: stringResource(related.format.labelRes)
          Text(
            text = subText,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
fun DetailsLoadingShimmer(modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Box(
      modifier = Modifier.fillMaxWidth().height(256.dp).diagonalGlassShimmer()
    ) {
      MehrLottieLoadingBadge(
        modifier = Modifier.align(Alignment.Center)
      )
    }
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(16.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier =
          Modifier.width(118.dp)
            .aspectRatio(2f / 3f)
            .clip(RoundedCornerShape(20.dp))
            .diagonalGlassShimmer()
      )
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
          modifier =
            Modifier.fillMaxWidth(0.9f)
              .height(24.dp)
              .clip(RoundedCornerShape(8.dp))
              .diagonalGlassShimmer()
        )
        Box(
          modifier =
            Modifier.fillMaxWidth(0.6f)
              .height(16.dp)
              .clip(RoundedCornerShape(8.dp))
              .diagonalGlassShimmer()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          repeat(3) {
            Box(
              modifier =
                Modifier.width(56.dp)
                  .height(22.dp)
                  .clip(RoundedCornerShape(100.dp))
                  .diagonalGlassShimmer()
            )
          }
        }
      }
    }
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Box(
        modifier =
          Modifier.weight(1.2f)
            .height(50.dp)
            .clip(RoundedCornerShape(100.dp))
            .diagonalGlassShimmer()
      )
      Box(
        modifier =
          Modifier.weight(1f)
            .height(50.dp)
            .clip(RoundedCornerShape(100.dp))
            .diagonalGlassShimmer()
      )
    }
    repeat(4) {
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(72.dp)
            .clip(RoundedCornerShape(18.dp))
            .diagonalGlassShimmer()
      )
    }
  }
}

/**
 * 1.0.5: library-status row on the details screen — shown only while
 * the anime is in the watchlist. The pill shows the current status;
 * tapping "تغییر وضعیت" opens the status dialog (see DetailsScreen).
 * The status itself is local only and is changed from here, never
 * from the watchlist toggle next to it.
 */
@Composable
fun DetailsWatchlistStatusRow(
  currentStatus: WatchlistStatus,
  onChangeStatusClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // The pill is the current status; the button next to it says
      // what it does, so the row needs no separate title.
      Surface(
        shape = RoundedCornerShape(100.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
      ) {
        Text(
          text = stringResource(currentStatus.labelRes),
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
      }
      Spacer(modifier = Modifier.weight(1f))
      TextButton(
        onClick = onChangeStatusClick,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        modifier = Modifier.minimumInteractiveComponentSize().testTag("details_change_status_button"),
      ) {
        Text(
          text = stringResource(R.string.library_status_dialog_title),
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.primary,
        )
      }
    }
  }
}

/**
 * 1.0.5: countdown to the next episode of a currently-airing anime.
 * Shown only when [nextAiring] carries a known future airing time —
 * a null `timeUntilAiringSec` means "unknown", never "airing now", so
 * the card is hidden rather than showing a wrong countdown.
 */
@Composable
fun DetailsCountdownCard(
  nextAiring: NextAiringInfo,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.6 (#19): re-tick once a minute so the countdown moves while the
  // card stays on screen. The remaining time is recomputed from the
  // absolute airing instant, so drift never accumulates; a null
  // timeUntilAiringSec still means "unknown" and hides the card.
  if (nextAiring.timeUntilAiringSec == null) return
  var nowEpochSec by remember { mutableStateOf(System.currentTimeMillis() / 1000L) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(60_000L)
      nowEpochSec = System.currentTimeMillis() / 1000L
    }
  }
  val timeUntilSec = nextAiring.airingAtEpochSec - nowEpochSec
  if (timeUntilSec <= 0L) return
  Surface(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = Icons.Rounded.Schedule,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(22.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.details_next_airing_title),
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text =
            stringResource(
              R.string.details_next_airing_in,
              toPersianNumber(nextAiring.episode),
              formatCountdownDuration(timeUntilSec),
            ),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

/**
 * 1.0.5: formats a countdown (seconds until airing) as "X روز و Y
 * ساعت" / "X ساعت و Y دقیقه" / "X دقیقه". At most the two largest
 * units are shown; under a minute it is "به‌زودی". Numbers go through
 * [toPersianNumber] so the fa/en locale handling stays in one place.
 */
@Composable
private fun formatCountdownDuration(timeUntilSec: Long): String {
  if (timeUntilSec < 60L) return stringResource(R.string.details_countdown_soon)
  val days = (timeUntilSec / 86_400L).toInt()
  val hours = ((timeUntilSec % 86_400L) / 3_600L).toInt()
  val minutes = ((timeUntilSec % 3_600L) / 60L).toInt()
  return when {
    days > 0 && hours > 0 ->
      stringResource(
        R.string.details_countdown_days_hours,
        toPersianNumber(days),
        toPersianNumber(hours),
      )
    days > 0 ->
      stringResource(R.string.details_countdown_days_only, toPersianNumber(days))
    hours > 0 && minutes > 0 ->
      stringResource(
        R.string.details_countdown_hours_minutes,
        toPersianNumber(hours),
        toPersianNumber(minutes),
      )
    hours > 0 ->
      stringResource(R.string.details_countdown_hours_only, toPersianNumber(hours))
    else ->
      stringResource(R.string.details_countdown_minutes_only, toPersianNumber(minutes))
  }
}

/**
 * 1.0.5: studio row — the animation studio the source reports for this
 * anime ([Anime.studioName], already mapped from the details query).
 * Hidden when unknown.
 */
@Composable
fun DetailsStudioRow(
  studioName: String,
  modifier: Modifier = Modifier,
) {
  if (studioName.isBlank()) return
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = stringResource(R.string.details_studio_label),
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
      )
      Text(
        text = studioName,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

/**
 * 1.0.5: characters row — main roles first (the query sorts by role),
 * at most 10. Each card shows the portrait, the name, the role pill
 * and the Japanese voice actor when the source knows one. Hidden when
 * the list is empty.
 */
@Composable
fun DetailsCharactersRow(
  characters: List<AnimeCharacter>,
  modifier: Modifier = Modifier,
) {
  if (characters.isEmpty()) return
  val mehrColors = LocalMehrColors.current
  val rowState = rememberLazyListState()
  val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = rowState)

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    HomeSectionHeader(
      title = stringResource(R.string.details_characters_title),
      showSeeAll = false,
    )

    LazyRow(
      state = rowState,
      flingBehavior = snapFlingBehavior,
      modifier = Modifier.fillMaxWidth().testTag("details_characters_row"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // 1.0.31: key is id + name, not id alone — before this fix every
      // character parsed with id 0 (the payload field is `cid`, see
      // AnimexApiClient.parseExtrasCharacters), so the second character
      // threw Key "0" was already used and crashed the details page.
      items(items = characters, key = { "character_${it.id}_${it.name}" }) { character ->
        val cardShape = RoundedCornerShape(16.dp)
        Column(
          modifier = Modifier.width(110.dp).testTag("details_character_${character.id}"),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Surface(
            modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f),
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.35f)),
          ) {
            Box(modifier = Modifier.fillMaxWidth()) {
              PosterImage(
                candidates = listOf(character.imageUrl),
                contentDescription = character.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
              )
              Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                shape = RoundedCornerShape(100.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                border =
                  BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
              ) {
                Text(
                  text = stringResource(characterRoleLabelRes(character.role)),
                  style =
                    MaterialTheme.typography.labelSmall.copy(
                      fontSize = 10.sp,
                      fontWeight = FontWeight.Bold,
                    ),
                  color = MaterialTheme.colorScheme.primary,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
              }
            }
          }

          Text(
            text = character.name,
            style =
              MaterialTheme.typography.titleSmall.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Bold,
              ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )

          character.voiceActorName?.takeIf { it.isNotBlank() }?.let { voiceActor ->
            Text(
              text =
                stringResource(R.string.details_character_voice_actor, voiceActor),
              style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }
  }
}

private fun characterRoleLabelRes(role: String): Int =
  when (role.uppercase()) {
    "MAIN" -> R.string.details_character_main
    "SUPPORTING" -> R.string.details_character_supporting
    else -> R.string.details_character_background
  }
