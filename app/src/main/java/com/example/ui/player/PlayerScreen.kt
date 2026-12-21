package com.example.ui.player

import android.content.Context
import android.media.AudioManager
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ReportProblem
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.example.R
import com.example.data.remote.aniskip.SkipInterval
import com.example.data.remote.aniskip.SkipKind
import com.example.ui.components.PosterImage
import com.example.ui.components.localizeQualityLabel
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.CrimsonRed
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.LocalMehrColors
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private enum class PlayerSheetType {
  SPEED,
  SUBTITLE,
  QUALITY,
  AUDIO,
  MORE,
}

private enum class GestureFeedbackKind {
  VOLUME,
  BRIGHTNESS,
  SEEK_FORWARD,
  SEEK_BACKWARD,
}

private data class GestureFeedback(val kind: GestureFeedbackKind, val level: Float = 0f)

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
  player: ExoPlayer,
  animeTitle: String,
  episodeTitle: String,
  isPlaying: Boolean,
  isBuffering: Boolean,
  errorMessage: String?,
  currentPositionMs: Long,
  durationMs: Long,
  effectiveDurationMs: Long = durationMs,
  seekTargetMs: Long? = null,
  canSeek: Boolean = true,
  displayedCues: List<Cue> = emptyList(),
  playbackSpeed: Float,
  isFullscreen: Boolean,
  subtitlesEnabled: Boolean = true,
  subtitleStyle: PlayerSubtitleStyle,
  qualityOptions: List<PlayerQualityOption>,
  selectedQualityIndex: Int,
  // 1.0.11: the file's audio tracks for the AUDIO sheet, the track
  // actually selected, and the manual-pick callback (null clears the
  // override back to the Settings preference). Defaults keep older
  // callers compiling; the sheet/pill hide when the list is empty.
  // [hasManualAudioOverride] drives the sheet's "auto" row highlight:
  // auto is on when no manual pick is active for this episode.
  audioTracks: List<PlayerAudioTrack> = emptyList(),
  currentAudioTrack: PlayerAudioTrack? = null,
  hasManualAudioOverride: Boolean = false,
  onAudioTrackSelected: (PlayerAudioTrack?) -> Unit = {},
  hasPreviousEpisode: Boolean = false,
  hasNextEpisode: Boolean = false,
  isLocked: Boolean = false,
  upNextState: PlayerUpNextState? = null,
  onPlayNextNow: () -> Unit = {},
  onCancelUpNext: () -> Unit = {},
  // 1.0.5: the skip window the current position falls in (null when
  // outside any window), the auto-skip setting, and the external
  // player action. All default to "feature off" so older callers keep
  // compiling unchanged.
  skipWindow: SkipInterval? = null,
  autoSkipOpenings: Boolean = false,
  onSkipWindow: (SkipInterval) -> Unit = {},
  onAutoSkipOpeningsChanged: (Boolean) -> Unit = {},
  onPlayWithExternalPlayer: () -> Unit = {},
  onBackClick: () -> Unit,
  onPlayPauseToggle: () -> Unit,
  onSeekTo: (Long) -> Unit,
  onSeekBy: (Long) -> Unit,
  onSpeedSelected: (Float) -> Unit,
  onSubtitlesEnabledChanged: (Boolean) -> Unit = {},
  onSubtitleStyleChanged: (PlayerSubtitleStyle) -> Unit,
  onQualitySelected: (Int) -> Unit,
  onPlayPrevious: () -> Unit = {},
  onPlayNext: () -> Unit = {},
  onToggleLock: () -> Unit = {},
  onBrightnessChanged: (Float) -> Unit = {},
  onReportBrokenLink: () -> Unit = {},
  onToggleFullscreen: () -> Unit,
  onRetry: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val mehrColors = LocalMehrColors.current
  val neonGlassBorderBrush =
    remember(mehrColors) {
      Brush.linearGradient(
        colors =
          listOf(
            EmeraldGreen.copy(alpha = 0.78f),
            mehrColors.glassBorder.copy(alpha = 0.65f),
            CrimsonRed.copy(alpha = 0.72f),
          )
      )
    }
  val seekGradientBrush =
    remember { Brush.horizontalGradient(colors = listOf(EmeraldGreen, CrimsonRed)) }
  var controlsVisible by remember { mutableStateOf(true) }
  var activeSheet by remember { mutableStateOf<PlayerSheetType?>(null) }
  var isScrubbing by remember { mutableStateOf(false) }
  var scrubPositionMs by remember { mutableFloatStateOf(0f) }
  var reportSent by remember { mutableStateOf(false) }

  // Gesture layer state: transient volume/brightness/seek feedback.
  var gestureFeedback by remember { mutableStateOf<GestureFeedback?>(null) }
  val audioManager =
    remember(context) {
      context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
  val maxVolume =
    remember(audioManager) {
      audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    }

  LaunchedEffect(controlsVisible, isPlaying, activeSheet, isScrubbing, isLocked) {
    if (controlsVisible && isPlaying && activeSheet == null && !isScrubbing && !isLocked) {
      delay(3_500L)
      controlsVisible = false
    }
  }

  LaunchedEffect(gestureFeedback) {
    if (gestureFeedback != null) {
      delay(900L)
      gestureFeedback = null
    }
  }

  // When the episode changes (next/previous/auto-play), the report button
  // becomes available again for the new episode.
  LaunchedEffect(episodeNumberKey(animeTitle, episodeTitle)) {
    reportSent = false
  }

  val edgeTintColor = MaterialTheme.colorScheme.scrim
  val subtitleEdgeColor = Color.Black.toArgb()

  Box(
    modifier = modifier.fillMaxSize().background(Color.Black)
  ) {
    AndroidView(
      modifier = Modifier.fillMaxSize().testTag("player_video_surface"),
      factory = { ctx ->
        PlayerView(ctx).apply {
          layoutParams =
            ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
          useController = false
          resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
          keepScreenOn = true
          this.player = player
        }
      },
      update = { playerView ->
        if (playerView.player !== player) {
          playerView.player = player
        }
        // The built-in subtitle view stays off: subtitles are rendered by
        // our own SubtitleView below, fed with the activity's cue scheduler
        // so the sync offset can shift them. Otherwise every subtitle would
        // render twice.
        playerView.subtitleView?.visibility = View.GONE
      },
    )

    // Own subtitle layer: same style as before, but the cues come from the
    // activity (Player.Listener.onCues + offset scheduler), not from
    // PlayerView — that is what makes the sync offset possible for in-stream
    // subtitles (HLS-embedded and mkv-internal) without a custom decoder.
    AndroidView(
      modifier = Modifier.fillMaxSize().testTag("player_subtitle_view"),
      factory = { ctx ->
        SubtitleView(ctx).apply {
          layoutParams =
            ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
          visibility = View.GONE
        }
      },
      update = { subtitleView ->
        subtitleView.visibility =
          if (subtitlesEnabled) View.VISIBLE else View.GONE
        subtitleView.setApplyEmbeddedStyles(false)
        subtitleView.setApplyEmbeddedFontSizes(false)
        subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleStyle.fontSizeSp)
        subtitleView.setBottomPaddingFraction(subtitleStyle.verticalPosition.bottomPaddingFraction)
        @Suppress("DEPRECATION")
        subtitleView.setStyle(
          CaptionStyleCompat(
            subtitleStyle.textColor.androidColor,
            subtitleStyle.background.androidColor,
            android.graphics.Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            subtitleEdgeColor,
            subtitleStyle.resolveTypeface(),
          )
        )
        subtitleView.setCues(displayedCues)
      },
    )

    // Gesture layer: single tap toggles the controls, double-tap left/right
    // seeks ∓10s, vertical drag on the right changes volume and on the left
    // changes screen brightness. It sits above the video/subtitle views but
    // below every control, so buttons and the seek bar keep working: touches
    // on them are handled by the controls themselves. When the screen is
    // locked the layer ignores everything (only the unlock button above it
    // stays usable).
    Box(
      modifier =
        Modifier.fillMaxSize()
          .pointerInput(isLocked) {
            detectTapGestures(
              onTap = {
                if (!isLocked) {
                  controlsVisible = !controlsVisible
                }
              },
              onDoubleTap = { offset ->
                if (isLocked) return@detectTapGestures
                if (offset.x < size.width / 2f) {
                  onSeekBy(-10_000L)
                  gestureFeedback =
                    GestureFeedback(GestureFeedbackKind.SEEK_BACKWARD)
                } else {
                  onSeekBy(10_000L)
                  gestureFeedback =
                    GestureFeedback(GestureFeedbackKind.SEEK_FORWARD)
                }
              },
            )
          }
          .pointerInput(isLocked) {
            var dragIsVolume: Boolean? = null
            var dragStartVolume = 0
            var dragStartBrightness = 0.5f
            var dragAccumulatedPx = 0f
            detectVerticalDragGestures(
              onDragStart = { offset ->
                if (isLocked) return@detectVerticalDragGestures
                dragIsVolume = offset.x >= size.width / 2f
                dragAccumulatedPx = 0f
                if (dragIsVolume == true) {
                  dragStartVolume =
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                } else {
                  dragStartBrightness = currentBrightnessForGesture(context)
                }
              },
              onVerticalDrag = { _, dragAmount ->
                if (isLocked || dragIsVolume == null) return@detectVerticalDragGestures
                dragAccumulatedPx += dragAmount
                if (dragIsVolume == true) {
                  // ~600px of drag spans the whole volume range.
                  val newVolume =
                    (dragStartVolume - dragAccumulatedPx / 600f * maxVolume)
                      .roundToInt()
                      .coerceIn(0, maxVolume)
                  audioManager.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    newVolume,
                    0,
                  )
                  gestureFeedback =
                    GestureFeedback(
                      GestureFeedbackKind.VOLUME,
                      newVolume.toFloat() / maxVolume.toFloat(),
                    )
                } else {
                  val newBrightness =
                    (dragStartBrightness - dragAccumulatedPx / 600f)
                      .coerceIn(0.05f, 1f)
                  onBrightnessChanged(newBrightness)
                  gestureFeedback =
                    GestureFeedback(GestureFeedbackKind.BRIGHTNESS, newBrightness)
                }
              },
              onDragEnd = { dragIsVolume = null },
              onDragCancel = { dragIsVolume = null },
            )
          }
    )

    // Buffering indicator: small pill inside the player, no dialog.
    if (isBuffering && errorMessage == null) {
      Surface(
        modifier = Modifier.align(Alignment.Center).testTag("player_buffering_indicator"),
        shape = RoundedCornerShape(20.dp),
        color = mehrColors.glassSurface.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.5f)),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.5.dp,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = stringResource(R.string.player_buffering),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
    }

    // Error state overlay, with the broken-link report button.
    if (errorMessage != null) {
      Surface(
        modifier =
          Modifier.align(Alignment.Center)
            .padding(24.dp)
            .widthIn(max = 420.dp)
            .testTag("player_error_card"),
        shape = RoundedCornerShape(24.dp),
        color = mehrColors.glassSurface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
      ) {
        Column(
          modifier = Modifier.padding(22.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = stringResource(R.string.player_error_retry),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
          )
          Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
              onClick = onRetry,
              shape = RoundedCornerShape(100.dp),
              modifier = Modifier.minimumInteractiveComponentSize().testTag("player_retry_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(text = stringResource(R.string.action_retry))
            }
            Button(
              onClick = onBackClick,
              shape = RoundedCornerShape(100.dp),
              colors =
                ButtonDefaults.buttonColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                  contentColor = MaterialTheme.colorScheme.onSurface,
                ),
              modifier =
                Modifier.minimumInteractiveComponentSize().testTag("player_error_back"),
            ) {
              Text(text = stringResource(R.string.cd_back))
            }
          }
          // fix267: the error card always has an escape —
          // external player, or picking another quality —
          // not only retry/back.
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(
              onClick = onPlayWithExternalPlayer,
              modifier =
                Modifier.minimumInteractiveComponentSize()
                  .testTag("player_error_external"),
            ) {
              Text(text = stringResource(R.string.player_external_player))
            }
            if (qualityOptions.isNotEmpty()) {
              TextButton(
                onClick = { activeSheet = PlayerSheetType.QUALITY },
                modifier =
                  Modifier.minimumInteractiveComponentSize()
                    .testTag("player_error_quality"),
              ) {
                Text(text = stringResource(R.string.player_quality_label))
              }
            }
          }
          if (reportSent) {
            Text(
              text = stringResource(R.string.player_report_broken_link_done),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.primary,
              textAlign = TextAlign.Center,
            )
          } else {
            TextButton(
              onClick = {
                reportSent = true
                onReportBrokenLink()
              },
              modifier =
                Modifier.minimumInteractiveComponentSize()
                  .testTag("player_report_broken_link_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.ReportProblem,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(text = stringResource(R.string.player_report_broken_link))
            }
          }
        }
      }
    }

    // Up Next Episode Overlay Card
    AnimatedVisibility(
      visible = upNextState != null && errorMessage == null,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier =
        Modifier.align(Alignment.BottomEnd)
          .navigationBarsPadding()
          .padding(horizontal = 20.dp, vertical = 88.dp),
    ) {
      upNextState?.let { nextState ->
        Surface(
          modifier = Modifier.widthIn(max = 360.dp).testTag("player_up_next_card"),
          shape = RoundedCornerShape(22.dp),
          color = mehrColors.glassSurface.copy(alpha = 0.94f),
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
          shadowElevation = 10.dp,
        ) {
          Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Row(
              horizontalArrangement = Arrangement.spacedBy(12.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Surface(
                modifier = Modifier.width(56.dp).aspectRatio(2f / 3f),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
              ) {
                PosterImage(
                  candidates = listOf(nextState.coverImageUrl),
                  contentDescription = nextState.nextEpisodeTitle,
                  contentScale = ContentScale.Crop,
                  modifier = Modifier.fillMaxSize(),
                )
              }

              Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Surface(
                  shape = RoundedCornerShape(100.dp),
                  color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                ) {
                  Text(
                    text = stringResource(R.string.player_up_next_badge),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                  )
                }

                Text(
                  text = nextState.nextEpisodeTitle,
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                  color = Color.White,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )

                val statusText =
                  when {
                    nextState.errorMessage != null -> nextState.errorMessage
                    nextState.isLoading -> stringResource(R.string.player_up_next_loading)
                    nextState.autoPlayEnabled ->
                      stringResource(
                        R.string.player_up_next_countdown,
                        toPersianNumber(nextState.countdownSeconds.coerceAtLeast(0)),
                      )
                    else -> stringResource(R.string.player_up_next_ready)
                  }
                Text(
                  text = statusText,
                  style = MaterialTheme.typography.bodySmall,
                  color =
                    if (nextState.errorMessage != null) MaterialTheme.colorScheme.error
                    else Color.White.copy(alpha = 0.8f),
                )
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Button(
                onClick = onPlayNextNow,
                enabled = !nextState.isLoading,
                shape = RoundedCornerShape(100.dp),
                modifier =
                  Modifier.weight(1f)
                    .minimumInteractiveComponentSize()
                    .testTag("player_up_next_play_button"),
              ) {
                if (nextState.isLoading) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                  )
                } else {
                  Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(4.dp))
                  Text(
                    text = stringResource(R.string.player_up_next_play_now),
                    maxLines = 1,
                  )
                }
              }

              Button(
                onClick = onCancelUpNext,
                shape = RoundedCornerShape(100.dp),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                  ),
                modifier =
                  Modifier.minimumInteractiveComponentSize()
                    .testTag("player_up_next_cancel_button"),
              ) {
                Text(text = stringResource(R.string.action_cancel), maxLines = 1)
              }
            }
          }
        }
      }
    }

    // Overlay Controls (hidden while the screen is locked)
    AnimatedVisibility(
      visible = controlsVisible && errorMessage == null && !isLocked,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.fillMaxSize(),
    ) {
      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(
              Brush.verticalGradient(
                colors =
                  listOf(
                    edgeTintColor.copy(alpha = 0.78f),
                    edgeTintColor.copy(alpha = 0.18f),
                    edgeTintColor.copy(alpha = 0.86f),
                  )
              )
            )
      ) {
        // Top Glassmorphic Control Bar (RTL)
        Row(
          modifier =
            Modifier.fillMaxWidth()
              .align(Alignment.TopCenter)
              .statusBarsPadding()
              .padding(horizontal = 16.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Surface(
            shape = CircleShape,
            color = mehrColors.glassSurface.copy(alpha = 0.76f),
            border = BorderStroke(1.dp, neonGlassBorderBrush),
          ) {
            IconButton(
              onClick = onBackClick,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("player_back_button"),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.cd_back),
                tint = Color.White,
              )
            }
          }

          Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = animeTitle,
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              color = Color.White,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = episodeTitle,
              style = MaterialTheme.typography.bodySmall,
              color = Color.White.copy(alpha = 0.85f),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          Surface(
            shape = CircleShape,
            color = mehrColors.glassSurface.copy(alpha = 0.76f),
            border = BorderStroke(1.dp, neonGlassBorderBrush),
          ) {
            IconButton(
              onClick = onToggleFullscreen,
              modifier =
                Modifier.minimumInteractiveComponentSize().testTag("player_fullscreen_button"),
            ) {
              Icon(
                imageVector =
                  if (isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                contentDescription = stringResource(R.string.cd_fullscreen),
                tint = Color.White,
              )
            }
          }
        }

        // Center Transport Controls: previous / -10s / play-pause / +10s / next
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
          Row(
            modifier = Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(
              shape = CircleShape,
              color = mehrColors.glassSurface.copy(alpha = 0.76f),
              border = BorderStroke(1.dp, neonGlassBorderBrush),
            ) {
              IconButton(
                onClick = onPlayPrevious,
                enabled = hasPreviousEpisode,
                modifier =
                  Modifier.size(48.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("player_previous_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.SkipPrevious,
                  contentDescription = stringResource(R.string.cd_previous_episode),
                  tint =
                    if (hasPreviousEpisode) Color.White
                    else Color.White.copy(alpha = 0.35f),
                  modifier = Modifier.size(26.dp),
                )
              }
            }

            Surface(
              shape = CircleShape,
              color = mehrColors.glassSurface.copy(alpha = 0.76f),
              border = BorderStroke(1.dp, neonGlassBorderBrush),
            ) {
              IconButton(
                onClick = { onSeekBy(-10_000L) },
                enabled = canSeek,
                modifier =
                  Modifier.size(52.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("player_rewind_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Replay10,
                  contentDescription = stringResource(R.string.cd_seek_backward),
                  tint =
                    if (canSeek) Color.White else Color.White.copy(alpha = 0.35f),
                  modifier = Modifier.size(28.dp),
                )
              }
            }

            Surface(
              shape = CircleShape,
              color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f),
              border = BorderStroke(1.5.dp, neonGlassBorderBrush),
              shadowElevation = 8.dp,
            ) {
              IconButton(
                onClick = onPlayPauseToggle,
                modifier =
                  Modifier.size(64.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("player_play_pause_button"),
              ) {
                Icon(
                  imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                  contentDescription = stringResource(R.string.cd_play_pause),
                  tint = MaterialTheme.colorScheme.onPrimary,
                  modifier = Modifier.size(36.dp),
                )
              }
            }

            Surface(
              shape = CircleShape,
              color = mehrColors.glassSurface.copy(alpha = 0.76f),
              border = BorderStroke(1.dp, neonGlassBorderBrush),
            ) {
              IconButton(
                onClick = { onSeekBy(10_000L) },
                enabled = canSeek,
                modifier =
                  Modifier.size(52.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("player_forward_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Forward10,
                  contentDescription = stringResource(R.string.cd_seek_forward),
                  tint =
                    if (canSeek) Color.White else Color.White.copy(alpha = 0.35f),
                  modifier = Modifier.size(28.dp),
                )
              }
            }

            Surface(
              shape = CircleShape,
              color = mehrColors.glassSurface.copy(alpha = 0.76f),
              border = BorderStroke(1.dp, neonGlassBorderBrush),
            ) {
              IconButton(
                onClick = onPlayNext,
                enabled = hasNextEpisode,
                modifier =
                  Modifier.size(48.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("player_next_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.SkipNext,
                  contentDescription = stringResource(R.string.cd_next_episode),
                  tint =
                    if (hasNextEpisode) Color.White
                    else Color.White.copy(alpha = 0.35f),
                  modifier = Modifier.size(26.dp),
                )
              }
            }
          }
        }

        // Bottom Bar: Gradient Seek Slider + Glass Action Pills
        Surface(
          modifier =
            Modifier.fillMaxWidth()
              .align(Alignment.BottomCenter)
              .navigationBarsPadding()
              .padding(horizontal = 16.dp, vertical = 14.dp),
          shape = RoundedCornerShape(24.dp),
          color = mehrColors.glassSurface.copy(alpha = 0.80f),
          border = BorderStroke(1.2.dp, neonGlassBorderBrush),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            // The timeline end is the *effective* duration: the real duration
            // when the stream reports one, otherwise the furthest reachable
            // point (buffered end / furthest position seen). The old code
            // clamped the position into [0, max(duration, 1)] so with an
            // unknown duration the elapsed time was stuck at 00:00 and the
            // slider could not move at all — see NOTES.md.
            val safeDuration = effectiveDurationMs.coerceAtLeast(1L)
            val displayedPosition =
              when {
                isScrubbing -> scrubPositionMs.toLong()
                seekTargetMs != null -> seekTargetMs
                else -> currentPositionMs.coerceAtLeast(0L)
              }

            // Keep timeline LTR so scrubbing right advances forward
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Text(
                  text = formatPlaybackTime(displayedPosition),
                  style = MaterialTheme.typography.labelMedium,
                  color = Color.White,
                )

                Slider(
                  value = displayedPosition.toFloat().coerceIn(0f, safeDuration.toFloat()),
                  onValueChange = { newVal ->
                    isScrubbing = true
                    scrubPositionMs = newVal
                  },
                  onValueChangeFinished = {
                    isScrubbing = false
                    onSeekTo(scrubPositionMs.toLong())
                  },
                  valueRange = 0f..safeDuration.toFloat(),
                  enabled = canSeek,
                  modifier = Modifier.weight(1f).testTag("player_seek_slider"),
                  colors =
                    SliderDefaults.colors(
                      thumbColor = EmeraldGreen,
                      activeTrackColor = EmeraldGreen,
                      inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                  thumb = {
                    Box(
                      modifier =
                        Modifier.size(16.dp)
                          .clip(CircleShape)
                          .background(seekGradientBrush)
                          .border(2.dp, Color.White, CircleShape)
                    )
                  },
                  track = { sliderState ->
                    val range =
                      (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                        .coerceAtLeast(1f)
                    val fraction =
                      ((sliderState.value - sliderState.valueRange.start) / range).coerceIn(0f, 1f)
                    Box(
                      modifier =
                        Modifier.fillMaxWidth()
                          .height(6.dp)
                          .clip(CircleShape)
                          .background(Color.White.copy(alpha = 0.22f))
                    ) {
                      Box(
                        modifier =
                          Modifier.fillMaxWidth(fraction)
                            .height(6.dp)
                            .clip(CircleShape)
                            .background(seekGradientBrush)
                      )
                    }
                  },
                )

                Text(
                  text = formatPlaybackTime(effectiveDurationMs.coerceAtLeast(0L)),
                  style = MaterialTheme.typography.labelMedium,
                  color = Color.White.copy(alpha = 0.8f),
                )
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              val speedDigits = toPersianDigitsString(playbackSpeed.toString().replace('.', '٫'))
              PlayerControlPill(
                icon = Icons.Rounded.Speed,
                label = stringResource(R.string.player_speed_value, speedDigits),
                borderBrush = neonGlassBorderBrush,
                onClick = { activeSheet = PlayerSheetType.SPEED },
                testTag = "player_speed_chip",
              )

              PlayerControlPill(
                icon = Icons.Rounded.ClosedCaption,
                label = stringResource(R.string.player_subtitle_style),
                borderBrush = neonGlassBorderBrush,
                onClick = { activeSheet = PlayerSheetType.SUBTITLE },
                testTag = "player_subtitle_chip",
              )

              // 1.0.11: audio language pill — the file's current audio
              // track. Hidden when the file reports no audio tracks.
              // The label is the language (ژاپنی / انگلیسی / …), never
              // a source name.
              if (audioTracks.isNotEmpty()) {
                PlayerControlPill(
                  icon = Icons.Rounded.VolumeUp,
                  label = audioTrackDisplayLabel(currentAudioTrack),
                  borderBrush = neonGlassBorderBrush,
                  onClick = { activeSheet = PlayerSheetType.AUDIO },
                  testTag = "player_audio_chip",
                )
              }

              if (qualityOptions.isNotEmpty()) {
                val activeQuality =
                  qualityOptions.getOrNull(selectedQualityIndex)?.qualityLabel?.let {
                    localizeQualityLabel(it)
                  } ?: stringResource(R.string.player_quality_label)
                PlayerControlPill(
                  icon = Icons.Rounded.HighQuality,
                  label = activeQuality,
                  borderBrush = neonGlassBorderBrush,
                  onClick = { activeSheet = PlayerSheetType.QUALITY },
                  testTag = "player_quality_chip",
                )
              }

              PlayerControlPill(
                icon = Icons.Rounded.Lock,
                label = stringResource(R.string.player_lock),
                borderBrush = neonGlassBorderBrush,
                onClick = onToggleLock,
                testTag = "player_lock_chip",
              )

              // 1.0.5: more menu — external player + auto-skip toggle.
              PlayerControlPill(
                icon = Icons.Rounded.MoreVert,
                label = stringResource(R.string.player_more_options),
                borderBrush = neonGlassBorderBrush,
                onClick = { activeSheet = PlayerSheetType.MORE },
                testTag = "player_more_chip",
              )
            }
          }
        }
      }
    }

    // 1.0.5: skip button, Netflix-style, bottom-end above the bottom
    // bar. It shows only while the position is inside a window
    // (skipWindow is null otherwise) — with auto-skip on it is rarely
    // seen, because the position jumps past the window end; if the user
    // seeks back into the window, this button is their way out. It
    // stays visible when the controls auto-hide (like Netflix) and
    // hides while locked, in an error state, or with a sheet open.
    // It sits above the controls overlay in composition order, so the
    // gradient never dims it. The Up Next card uses the same slot, but
    // the two never coincide: Up Next only appears at STATE_ENDED,
    // when the position is at/past every window end.
    if (skipWindow != null && errorMessage == null && !isLocked && activeSheet == null) {
      Button(
        onClick = { onSkipWindow(skipWindow) },
        shape = RoundedCornerShape(100.dp),
        colors =
          ButtonDefaults.buttonColors(
            containerColor = Color.White,
            contentColor = Color.Black,
          ),
        modifier =
          Modifier.align(Alignment.BottomEnd)
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 88.dp)
            .minimumInteractiveComponentSize()
            .testTag("player_skip_button"),
      ) {
        Text(
          text =
            stringResource(
              if (skipWindow.kind == SkipKind.OPENING) R.string.player_skip_opening
              else R.string.player_skip_ending
            ),
          maxLines = 1,
        )
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
          imageVector = Icons.Rounded.SkipNext,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
      }
    }

    // Locked: only the unlock button stays usable; playback keeps going.
    if (isLocked) {
      Surface(
        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 16.dp),
        shape = CircleShape,
        color = mehrColors.glassSurface.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, neonGlassBorderBrush),
      ) {
        IconButton(
          onClick = onToggleLock,
          modifier =
            Modifier.size(56.dp)
              .minimumInteractiveComponentSize()
              .testTag("player_unlock_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.LockOpen,
            contentDescription = stringResource(R.string.cd_unlock),
            tint = Color.White,
            modifier = Modifier.size(28.dp),
          )
        }
      }
    }

    // Transient gesture feedback (volume / brightness / ±10s seek).
    gestureFeedback?.let { feedback ->
      Surface(
        modifier = Modifier.align(Alignment.Center).testTag("player_gesture_feedback"),
        shape = RoundedCornerShape(20.dp),
        color = mehrColors.glassSurface.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.5f)),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          when (feedback.kind) {
            GestureFeedbackKind.VOLUME -> {
              Icon(
                imageVector = Icons.Rounded.VolumeUp,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
              )
              Text(
                text =
                  stringResource(
                    R.string.percent_format,
                    toPersianNumber((feedback.level * 100).roundToInt()),
                  ),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
              )
            }
            GestureFeedbackKind.BRIGHTNESS -> {
              Icon(
                imageVector = Icons.Rounded.BrightnessMedium,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
              )
              Text(
                text =
                  stringResource(
                    R.string.percent_format,
                    toPersianNumber((feedback.level * 100).roundToInt()),
                  ),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
              )
            }
            GestureFeedbackKind.SEEK_FORWARD -> {
              Text(
                text = stringResource(R.string.player_seek_forward_feedback),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
              )
            }
            GestureFeedbackKind.SEEK_BACKWARD -> {
              Text(
                text = stringResource(R.string.player_seek_backward_feedback),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
              )
            }
          }
        }
      }
    }

    // Bottom Sheets for Speed, Subtitle Styling & Quality
    when (activeSheet) {
      PlayerSheetType.SPEED -> {
        ModalBottomSheet(
          onDismissRequest = { activeSheet = null },
          containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
          Column(
            modifier =
              Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            Text(
              text = stringResource(R.string.player_speed_label),
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              speeds.forEach { speed ->
                val selected = speed == playbackSpeed
                val speedDigits = toPersianDigitsString(speed.toString().replace('.', '٫'))
                SelectableSheetPill(
                  label = stringResource(R.string.player_speed_value, speedDigits),
                  selected = selected,
                  onClick = {
                    onSpeedSelected(speed)
                    activeSheet = null
                  },
                  testTag = "speed_option_$speed",
                )
              }
            }
            Spacer(modifier = Modifier.height(12.dp))
          }
        }
      }

      PlayerSheetType.SUBTITLE -> {
        ModalBottomSheet(
          onDismissRequest = { activeSheet = null },
          containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
          // LazyColumn (not a plain Column): ModalBottomSheet does not make
          // its content scrollable by itself, so in landscape — where the
          // sheet is at most one screen tall — a plain Column clipped the
          // sections below the fold (the reported bug: scrolling stopped at
          // the colour section and the background section was unreachable).
          // A LazyColumn scrolls its items no matter how short the sheet is.
          LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            item(key = "subtitle_toggle") {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = stringResource(R.string.player_subtitles_enabled),
                  style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Switch(
                  checked = subtitlesEnabled,
                  onCheckedChange = onSubtitlesEnabledChanged,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                      checkedTrackColor = MaterialTheme.colorScheme.primary,
                    ),
                  modifier = Modifier.testTag("player_subtitles_toggle"),
                )
              }
            }

            item(key = "subtitle_title") {
              Text(
                text = stringResource(R.string.player_subtitle_style),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
              )
            }

            item(key = "subtitle_style_editor") {
              // 1.0.60: one shared editor (see SubtitleStyleEditor.kt) —
              // the player sheet and the Settings popup show the same
              // controls over the same shared store.
              SubtitleStyleEditor(
                style = subtitleStyle,
                onStyleChanged = onSubtitleStyleChanged,
              )
            }
            item(key = "subtitle_bottom_space") {
              Spacer(modifier = Modifier.height(12.dp))
            }
          }
        }
      }

      PlayerSheetType.QUALITY -> {
        ModalBottomSheet(
          onDismissRequest = { activeSheet = null },
          containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
          Column(
            modifier =
              Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = stringResource(R.string.player_quality_label),
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            // One row per distinct quality label: the same label can appear
            // more than once in the resolved links, and showing it twice
            // would be confusing. Tapping a row picks the first link with
            // that label; the highlight follows the selected link's label.
            val selectedLabel =
              qualityOptions.getOrNull(selectedQualityIndex)?.qualityLabel
                ?.trim()
                ?.lowercase()
            val seenLabels = LinkedHashSet<String>()
            qualityOptions.forEachIndexed { index, option ->
              val labelKey = option.qualityLabel.trim().lowercase()
              if (!seenLabels.add(labelKey)) return@forEachIndexed
              val selected = selectedLabel != null && labelKey == selectedLabel
              Surface(
                modifier =
                  Modifier.fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                      onQualitySelected(index)
                      activeSheet = null
                    }
                    .testTag("quality_option_$index"),
                shape = RoundedCornerShape(16.dp),
                color =
                  if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                  else MaterialTheme.colorScheme.surfaceContainerHigh,
                border =
                  BorderStroke(
                    width = 1.dp,
                    color =
                      if (selected) MaterialTheme.colorScheme.primary
                      else MaterialTheme.colorScheme.outlineVariant,
                  ),
              ) {
                Row(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = localizeQualityLabel(option.qualityLabel),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color =
                      if (selected) MaterialTheme.colorScheme.primary
                      else MaterialTheme.colorScheme.onSurface,
                  )
                  if (selected) {
                    Icon(
                      imageVector = Icons.Rounded.Check,
                      contentDescription = null,
                      tint = MaterialTheme.colorScheme.primary,
                    )
                  }
                }
              }
            }
            Spacer(modifier = Modifier.height(12.dp))
          }
        }
      }

      // 1.0.11: audio language sheet — one row per audio track of the
      // file, plus an "auto" row that clears the manual override and
      // returns to the Settings preference. The rows show the language
      // (ژاپنی / انگلیسی / …) and, when the file carries one, its own
      // track label. A file with a single track shows just that track
      // plus auto — the choice is still meaningful (it is the
      // confirmation of what is playing).
      PlayerSheetType.AUDIO -> {
        ModalBottomSheet(
          onDismissRequest = { activeSheet = null },
          containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
          Column(
            modifier =
              Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = stringResource(R.string.player_audio_label),
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            AudioSheetRow(
              label = stringResource(R.string.player_audio_auto),
              selected = !hasManualAudioOverride,
              onClick = {
                onAudioTrackSelected(null)
                activeSheet = null
              },
              testTag = "audio_option_auto",
            )
            audioTracks.forEach { track ->
              val selected = currentAudioTrack == track
              val label =
                track.label?.takeIf { it.isNotBlank() }?.let { fileLabel ->
                  "${audioTrackDisplayLabel(track)} ($fileLabel)"
                } ?: audioTrackDisplayLabel(track)
              AudioSheetRow(
                label = label,
                selected = selected,
                onClick = {
                  onAudioTrackSelected(track)
                  activeSheet = null
                },
                testTag = "audio_option_${track.groupIndex}_${track.trackIndex}",
              )
            }
            Spacer(modifier = Modifier.height(12.dp))
          }
        }
      }

      PlayerSheetType.MORE -> {
        ModalBottomSheet(
          onDismissRequest = { activeSheet = null },
          containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
          Column(
            modifier =
              Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = stringResource(R.string.player_more_options),
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
            )

            // External player: hands the current stream to another video
            // app through a system chooser (same row style as quality).
            Surface(
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .clip(RoundedCornerShape(16.dp))
                  .clickable {
                    activeSheet = null
                    onPlayWithExternalPlayer()
                  }
                  .testTag("player_external_player_row"),
              shape = RoundedCornerShape(16.dp),
              color = MaterialTheme.colorScheme.surfaceContainerHigh,
              border =
                BorderStroke(
                  width = 1.dp,
                  color = MaterialTheme.colorScheme.outlineVariant,
                ),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Icon(
                  imageVector = Icons.Rounded.OpenInNew,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(22.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                  Text(
                    text = stringResource(R.string.player_external_player),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = stringResource(R.string.player_external_player_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }

            // Auto-skip openings/endings: persisted in the shared
            // settings store (same row style as the subtitle toggle).
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
              ) {
                Text(
                  text = stringResource(R.string.player_auto_skip_openings),
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = stringResource(R.string.player_auto_skip_openings_desc),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = autoSkipOpenings,
                onCheckedChange = onAutoSkipOpeningsChanged,
                colors =
                  SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                  ),
                modifier = Modifier.testTag("player_auto_skip_toggle"),
              )
            }

            Spacer(modifier = Modifier.height(12.dp))
          }
        }
      }

      null -> Unit
    }
  }
}

@Composable
private fun PlayerControlPill(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  label: String,
  borderBrush: Brush,
  onClick: () -> Unit,
  testTag: String,
) {
  val mehrColors = LocalMehrColors.current
  val shape = RoundedCornerShape(100.dp)
  Surface(
    modifier =
      Modifier.minimumInteractiveComponentSize()
        .clip(shape)
        .clickable(onClick = onClick)
        .testTag(testTag),
    shape = shape,
    color = mehrColors.glassSurface.copy(alpha = 0.82f),
    border = BorderStroke(1.dp, borderBrush),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(16.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        color = Color.White,
        maxLines = 1,
      )
    }
  }
}


/**
 * 1.0.11: the display label of an audio track — its language
 * (ژاپنی / انگلیسی / فارسی), or "نامشخص" when the file does not say.
 * The file's own label is shown next to it by the sheet row, not here.
 */
@Composable
private fun audioTrackDisplayLabel(track: PlayerAudioTrack?): String =
  when (track?.languageCode) {
    "ja" -> stringResource(R.string.settings_audio_japanese)
    "en" -> stringResource(R.string.settings_audio_english)
    "fa" -> stringResource(R.string.settings_lang_persian)
    else -> stringResource(R.string.player_audio_unknown)
  }

/** 1.0.11: one row of the audio sheet — same look as the quality sheet's rows. */
@Composable
private fun AudioSheetRow(
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
  testTag: String,
) {
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .minimumInteractiveComponentSize()
        .clip(RoundedCornerShape(16.dp))
        .clickable(onClick = onClick)
        .testTag(testTag),
    shape = RoundedCornerShape(16.dp),
    color =
      if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
      else MaterialTheme.colorScheme.surfaceContainerHigh,
    border =
      BorderStroke(
        width = 1.dp,
        color =
          if (selected) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.outlineVariant,
      ),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = label,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color =
          if (selected) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.onSurface,
      )
      if (selected) {
        Icon(
          imageVector = Icons.Rounded.Check,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
      }
    }
  }
}

private fun formatPlaybackTime(ms: Long): String {
  val totalSeconds = (ms / 1_000L).coerceAtLeast(0L)
  val hours = totalSeconds / 3600L
  val minutes = (totalSeconds % 3600L) / 60L
  val seconds = totalSeconds % 60L
  val formatted =
    if (hours > 0) {
      String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
      String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
    }
  return toPersianDigitsString(formatted)
}


private fun episodeNumberKey(animeTitle: String, episodeTitle: String): String =
  "$animeTitle|$episodeTitle"

/**
 * Brightness to start a brightness drag from: the window's current value,
 * or 0.5 when the window follows the system setting (screenBrightness < 0).
 */
private fun currentBrightnessForGesture(context: Context): Float {
  val activity = context as? android.app.Activity ?: return 0.5f
  val current = activity.window.attributes.screenBrightness
  return if (current >= 0f) current else 0.5f
}
