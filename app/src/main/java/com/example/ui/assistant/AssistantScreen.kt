package com.example.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.ComicSummary
import kotlinx.coroutines.delay
import com.example.ui.components.PosterImage

/**
 * fix220 sample 1 + 2: the assistant chat page in the Manga theme
 * (ink black, paper white, red accent, thick frames, halftone
 * dots — the same palette as AppThemeMode.MANGA) with horizontal
 * result cards, and the always-visible floating button at the
 * bottom of every page. Sample 3 was dropped. The page creates
 * nothing: cards are real search hits and open the real details
 * page, where playback lives.
 */
private val MangaInk = Color(0xFF101010)
private val MangaPaper = Color(0xFFF5F5F5)
private val MangaSurface = Color(0xFF1B1B1B)
private val MangaSurfaceHigh = Color(0xFF232323)
private val MangaRed = Color(0xFFE62E2E)
private val MangaMuted = Color(0xFFB8B8B8)

/** Sample 2: floating assistant button, bottom of every page. */
@Composable
fun AssistantFab(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier =
      modifier
        .drawBehind {
          // Red offset shadow, Manga frame style.
          drawRoundRect(
            color = MangaRed,
            topLeft = Offset(5f, 5f),
            size = size,
            cornerRadius =
              androidx.compose.ui.geometry.CornerRadius(
                size.height / 2f,
                size.height / 2f,
              ),
          )
        }
        .clip(RoundedCornerShape(50))
        .background(MangaPaper)
        .border(2.dp, MangaInk, RoundedCornerShape(50))
        .clickable { onClick() }
        .padding(horizontal = 16.dp, vertical = 11.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      imageVector = Icons.Rounded.AutoAwesome,
      contentDescription = null,
      tint = MangaRed,
      modifier = Modifier.size(20.dp),
    )
    Spacer(Modifier.width(7.dp))
    Text(
      text = stringResource(R.string.assistant_fab_label),
      color = MangaInk,
      fontWeight = FontWeight.Bold,
      style = MaterialTheme.typography.labelLarge,
    )
  }
}

@Composable
fun AssistantScreen(
  viewModel: AssistantViewModel,
  onBackClick: () -> Unit,
  // fix230/fix252: (id, sharedKey, seedTitle, seedPosterUrl,
  // seedPosterAlternates, seedTitleAlternates) — the whole
  // card seed, alternates included.
  onOpenAnimeDetails:
    (Int, String, String?, String?, List<String>, List<String>) -> Unit,
  onOpenComicDetails: (comicId: String, seed: ComicSummary?) -> Unit,
  onNavigate: (AssistantDestination) -> Unit,
  modifier: Modifier = Modifier,
) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val listState = rememberLazyListState()
  // fix227: the gate state must not go stale — refresh it when
  // returning to this page (e.g. back from unlocking) and every
  // 15 s while the page stays open, so a subscription expiring
  // mid-page hides adult cards at once.
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        viewModel.refreshAdultGate()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }
  LaunchedEffect(Unit) {
    viewModel.refreshAdultGate()
    while (true) {
      delay(15_000L)
      viewModel.refreshAdultGate()
    }
  }
  LaunchedEffect(state.messages.size, state.isThinking) {
    if (state.messages.isNotEmpty()) {
      listState.animateScrollToItem(state.messages.lastIndex)
    }
  }
  Column(
    modifier =
      modifier
        .fillMaxSize()
        .background(MangaInk)
        .drawBehind {
          // Halftone dot grid, very low alpha (Manga overlay).
          val step = 26f
          val dotColor = MangaPaper.copy(alpha = 0.045f)
          var y = step / 2f
          while (y < size.height) {
            var x = step / 2f
            while (x < size.width) {
              drawCircle(dotColor, radius = 2.2f, center = Offset(x, y))
              x += step
            }
            y += step
          }
        }
  ) {
    // Header: thick white frame bar.
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .background(MangaSurface)
          .border(1.dp, MangaPaper.copy(alpha = 0.25f))
          .padding(horizontal = 6.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBackClick) {
        Icon(
          imageVector = Icons.Rounded.ArrowBack,
          contentDescription = stringResource(R.string.assistant_back),
          tint = MangaPaper,
        )
      }
      Box(
        modifier =
          Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(MangaPaper)
            .border(2.dp, MangaRed, CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.AutoAwesome,
          contentDescription = null,
          tint = MangaInk,
          modifier = Modifier.size(20.dp),
        )
      }
      Spacer(Modifier.width(10.dp))
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = stringResource(R.string.assistant_title),
          color = MangaPaper,
          fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.titleMedium,
        )
        Text(
          text = stringResource(R.string.assistant_subtitle),
          color = MangaMuted,
          style = MaterialTheme.typography.bodySmall,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      IconButton(onClick = { viewModel.clearConversation() }) {
        Icon(
          imageVector = Icons.Rounded.RestartAlt,
          contentDescription = stringResource(R.string.assistant_clear),
          tint = MangaPaper,
        )
      }
    }

    LazyColumn(
      state = listState,
      modifier = Modifier.weight(1f).fillMaxWidth(),
      contentPadding = PaddingValues(14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (state.messages.isEmpty()) {
        item(key = "welcome") {
          AssistantBubble(
            text = stringResource(R.string.assistant_welcome),
          )
          Spacer(Modifier.height(10.dp))
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
              R.string.assistant_suggestion_1,
              R.string.assistant_suggestion_2,
              R.string.assistant_suggestion_3,
            ).forEach { res ->
              val suggestion = stringResource(res)
              Text(
                text = suggestion,
                color = MangaPaper,
                style = MaterialTheme.typography.bodyMedium,
                modifier =
                  Modifier
                    .clip(RoundedCornerShape(50))
                    .background(MangaSurfaceHigh)
                    .border(1.dp, MangaPaper.copy(alpha = 0.5f),
                      RoundedCornerShape(50))
                    .clickable {
                      viewModel.onInputChange(suggestion)
                      viewModel.send()
                    }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
              )
            }
          }
        }
      }
      items(state.messages, key = { it.id }) { message ->
        when (message.role) {
          AssistantRole.USER -> UserBubble(message.text)
          AssistantRole.ASSISTANT ->
            AssistantMessageBlock(
              message = message,
              adultUnlocked = state.adultUnlocked,
              isAdultUnlockedNow = { viewModel.adultUnlocked },
              onOpenAnimeDetails = onOpenAnimeDetails,
              onOpenComicDetails = onOpenComicDetails,
              onNavigate = onNavigate,
            )
        }
      }
      if (state.isThinking) {
        item(key = "thinking") {
          Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
              color = MangaRed,
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(9.dp))
            Text(
              text =
                stringResource(
                  if (state.isSearching) R.string.assistant_searching
                  else R.string.assistant_thinking
                ),
              color = MangaMuted,
              style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.width(12.dp))
            // fix228: cancel a stuck turn (the wait could reach
            // ~105 s with no way out but clearing the chat).
            Text(
              text = stringResource(R.string.action_cancel),
              color = MangaRed,
              style = MaterialTheme.typography.bodyMedium,
              modifier =
                Modifier
                  .clip(RoundedCornerShape(50))
                  .border(1.dp, MangaRed.copy(alpha = 0.6f),
                    RoundedCornerShape(50))
                  .clickable { viewModel.cancelTurn() }
                  .padding(horizontal = 12.dp, vertical = 6.dp),
            )
          }
        }
      }
      if (state.workerUnavailable) {
        item(key = "unavailable") {
          AssistantBubble(
            text = stringResource(R.string.assistant_worker_unavailable),
          )
        }
      }
    }

    // Input bar.
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .background(MangaSurface)
          .border(1.dp, MangaPaper.copy(alpha = 0.25f))
          .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      OutlinedTextField(
        value = state.input,
        onValueChange = viewModel::onInputChange,
        placeholder = {
          Text(
            text = stringResource(R.string.assistant_hint),
            color = MangaMuted,
          )
        },
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(24.dp),
        maxLines = 4,
        colors =
          OutlinedTextFieldDefaults.colors(
            focusedTextColor = MangaPaper,
            unfocusedTextColor = MangaPaper,
            focusedBorderColor = MangaPaper,
            unfocusedBorderColor = MangaPaper.copy(alpha = 0.4f),
            cursorColor = MangaRed,
            focusedContainerColor = MangaInk,
            unfocusedContainerColor = MangaInk,
          ),
      )
      Spacer(Modifier.width(10.dp))
      Box(
        modifier =
          Modifier
            .size(50.dp)
            .clip(CircleShape)
            .background(if (state.isThinking) MangaMuted else MangaRed)
            .border(2.dp, MangaPaper, CircleShape)
            .clickable(enabled = !state.isThinking) { viewModel.send() },
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Send,
          contentDescription = stringResource(R.string.assistant_send),
          tint = Color.White,
          modifier = Modifier.size(22.dp),
        )
      }
    }
  }
}

@Composable
private fun UserBubble(text: String) {
  Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
    Text(
      text = text,
      color = MangaInk,
      style = MaterialTheme.typography.bodyLarge,
      modifier =
        Modifier
          .fillMaxWidth(0.85f)
          .clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
          .background(MangaPaper)
          .border(2.dp, MangaInk, RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
          .padding(horizontal = 14.dp, vertical = 10.dp),
    )
  }
}

@Composable
private fun AssistantBubble(text: String) {
  if (text.isBlank()) return
  Row(modifier = Modifier.fillMaxWidth()) {
    Text(
      text = text,
      color = MangaPaper,
      style = MaterialTheme.typography.bodyLarge,
      modifier =
        Modifier
          .fillMaxWidth(0.88f)
          .clip(RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp))
          .background(MangaSurface)
          .border(
            1.5.dp,
            MangaPaper.copy(alpha = 0.65f),
            RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
          )
          .padding(horizontal = 14.dp, vertical = 10.dp),
    )
  }
}

@Composable
private fun AssistantMessageBlock(
  message: AssistantMessage,
  adultUnlocked: Boolean,
  isAdultUnlockedNow: () -> Boolean,
  onOpenAnimeDetails:
    (Int, String, String?, String?, List<String>, List<String>) -> Unit,
  onOpenComicDetails: (String, ComicSummary?) -> Unit,
  onNavigate: (AssistantDestination) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
    AssistantBubble(message.text)
    if (message.adultLocked) {
      Row(
        modifier =
          Modifier
            .clip(RoundedCornerShape(50))
            .background(MangaRed)
            .clickable { onNavigate(AssistantDestination.ADULT_SEARCH) }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Rounded.Lock,
          contentDescription = null,
          tint = Color.White,
          modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(7.dp))
        Text(
          text = stringResource(R.string.assistant_open_gate),
          color = Color.White,
          fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.labelLarge,
        )
      }
    }
    if (message.nearestOnly && message.cards.isNotEmpty()) {
      Text(
        text = stringResource(R.string.assistant_nearest),
        color = MangaMuted,
        style = MaterialTheme.typography.bodySmall,
      )
    }
    if (message.noResults) {
      AssistantBubble(stringResource(R.string.assistant_no_results))
    }
    if (message.noMoreResults) {
      AssistantBubble(
        stringResource(R.string.assistant_no_more_results),
      )
    }
    if (message.searchFailed) {
      AssistantBubble(stringResource(R.string.assistant_search_failed))
    }
    // fix225: adult cards render only while the gate is open.
    message.cards
      .filter { card -> !card.section.isAdult || adultUnlocked }
      .forEach { card ->
      AssistantResultCard(
        card = card,
        onClick = {
          // Live re-check: expiry between render and tap must not
          // open adult details.
          if (!card.section.isAdult || isAdultUnlockedNow()) {
            when (card) {
            is AssistantCard.AnimeCard ->
              onOpenAnimeDetails(
                card.anime.id,
                "assistant_poster_${card.anime.id}",
                card.anime.displayTitle,
                card.anime.coverImageUrl,
                card.anime.posterAlternates +
                  listOfNotNull(card.anime.bannerImageUrl),
                card.anime.titleCandidates,
              )
              is AssistantCard.ComicCard ->
                onOpenComicDetails(card.comic.id, card.comic)
            }
          }
        },
      )
    }
    if (message.navigateTo != AssistantDestination.NONE &&
      !message.adultLocked &&
      (message.navigateTo != AssistantDestination.COMIC_LIST ||
        adultUnlocked)
    ) {
      Text(
        text = stringResource(R.string.assistant_go),
        color = MangaInk,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.labelLarge,
        modifier =
          Modifier
            .clip(RoundedCornerShape(50))
            .background(MangaPaper)
            .border(2.dp, MangaInk, RoundedCornerShape(50))
            .clickable { onNavigate(message.navigateTo) }
            .padding(horizontal = 16.dp, vertical = 9.dp),
      )
    }
  }
}

/** Sample 1 result card: poster, full title, meta, play/details. */
@Composable
private fun AssistantResultCard(
  card: AssistantCard,
  onClick: () -> Unit,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .drawBehind {
          drawRoundRect(
            color = MangaRed.copy(alpha = 0.85f),
            topLeft = Offset(4f, 4f),
            size = size,
            cornerRadius =
              androidx.compose.ui.geometry.CornerRadius(14f, 14f),
          )
        }
        .clip(RoundedCornerShape(14.dp))
        .background(MangaSurface)
        .border(2.dp, MangaPaper, RoundedCornerShape(14.dp))
        .clickable { onClick() }
        .padding(10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    PosterImage(
      candidates =
        when (card) {
          is AssistantCard.AnimeCard -> card.anime.posterCandidates
          is AssistantCard.ComicCard ->
            listOf(card.comic.coverUrl) + card.comic.coverFallbackUrls
        },
      contentDescription = card.title,
      contentScale = ContentScale.Crop,
      modifier =
        Modifier
          .size(width = 62.dp, height = 88.dp)
          .clip(RoundedCornerShape(8.dp))
          .background(MangaSurfaceHigh)
          .border(1.dp, MangaPaper.copy(alpha = 0.5f), RoundedCornerShape(8.dp)),
    )
    Spacer(Modifier.width(12.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = card.title,
        color = MangaPaper,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.titleSmall,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.height(4.dp))
      Text(
        text = cardMeta(card),
        color = MangaMuted,
        style = MaterialTheme.typography.bodySmall,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.height(7.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = sectionLabel(card.section),
          color = MangaInk,
          fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.labelSmall,
          modifier =
            Modifier
              .clip(RoundedCornerShape(50))
              .background(MangaPaper)
              .padding(horizontal = 9.dp, vertical = 3.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
          text =
            stringResource(
              if (card is AssistantCard.ComicCard) {
                R.string.assistant_read
              } else {
                R.string.assistant_play
              }
            ),
          color = MangaRed,
          fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.labelMedium,
        )
      }
    }
    Box(
      modifier =
        Modifier
          .size(42.dp)
          .clip(CircleShape)
          .background(MangaRed)
          .border(2.dp, MangaPaper, CircleShape),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = Icons.Rounded.PlayArrow,
        contentDescription = stringResource(R.string.assistant_play),
        tint = Color.White,
        modifier = Modifier.size(24.dp),
      )
    }
  }
}

@Composable
private fun sectionLabel(section: AssistantSection): String =
  stringResource(
    when (section) {
      AssistantSection.ANIME -> R.string.assistant_section_anime
      AssistantSection.HENTAI -> R.string.assistant_section_hentai
      AssistantSection.SEX_VIDEO -> R.string.assistant_section_sex_video
      AssistantSection.ANIMATION -> R.string.assistant_section_animation
      AssistantSection.COMIC -> R.string.assistant_section_comic
      AssistantSection.NONE -> R.string.assistant_title
    }
  )

private fun cardMeta(card: AssistantCard): String =
  when (card) {
    is AssistantCard.AnimeCard -> {
      val anime = card.anime
      listOfNotNull(
        anime.seasonYear?.toString(),
        anime.averageScore?.let { "★ ${it / 10.0}" },
        anime.episodesCount?.let { "EP $it" },
        anime.durationMinutes?.let { "$it min" },
        anime.genres.take(3).joinToString("، ").ifBlank { null },
      ).joinToString("  •  ")
    }
    is AssistantCard.ComicCard -> {
      val comic = card.comic
      listOfNotNull(
        comic.rating?.let { "★ $it" },
        comic.chapterCount?.let { "CH $it" },
        comic.pageCount?.let { "$it p" },
        comic.genres.take(3).joinToString("، ").ifBlank { null },
      ).joinToString("  •  ")
    }
  }
