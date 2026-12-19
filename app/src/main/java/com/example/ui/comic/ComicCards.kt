package com.example.ui.comic

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicType
import com.example.ui.components.PosterImage
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors

/**
 * fix230: the comic cover — [PosterImage] (shared sequential
 * candidate loader) with the comic placeholder. Candidates are
 * tried in order, each only after the previous one failed:
 * the card's own cover first, then the same item's covers on
 * the next sources. A healthy first cover is one request,
 * exactly as before.
 */
@Composable
fun ComicCoverImage(
  candidates: List<String?>,
  contentDescription: String?,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  placeholder: Painter? = null,
  onAllFailed: (() -> Unit)? = null,
) {
  PosterImage(
    candidates = candidates,
    contentDescription = contentDescription,
    modifier = modifier,
    contentScale = contentScale,
    placeholder = placeholder ?: rememberPosterPlaceholderPainter(),
    onAllFailed = onAllFailed,
  )
}

/** fix230: [ComicCoverImage] for a card/details summary. */
@Composable
fun ComicCoverImage(
  comic: ComicSummary,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  placeholder: Painter? = null,
  onAllFailed: (() -> Unit)? = null,
) {
  ComicCoverImage(
    candidates = listOf(comic.coverUrl) + comic.coverFallbackUrls,
    contentDescription = comic.title,
    modifier = modifier,
    contentScale = contentScale,
    placeholder = placeholder,
    onAllFailed = onAllFailed,
  )
}

/**
 * 1.0.71: comic poster cards — same visual family as the anime
 * poster grid (2:3 cover, rating pill, two-line title), with the
 * comic meta line (type + chapters/pages) under the title. Source
 * names never appear; covers are Coil private-cache only.
 */
@Composable
fun ComicPosterCard(
  comic: ComicSummary,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val posterShape = RoundedCornerShape(16.dp)
  Column(
    modifier =
      modifier
        .clip(posterShape)
        .clickable(onClick = onClick)
        .testTag("comic_card_${comic.id}"),
    verticalArrangement = Arrangement.spacedBy(7.dp),
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f),
      shape = posterShape,
      color = MaterialTheme.colorScheme.surfaceContainerLow,
      border =
        BorderStroke(
          width = 1.dp,
          color = LocalMehrColors.current.glassBorder.copy(alpha = 0.36f),
        ),
    ) {
      Box(modifier = Modifier.fillMaxSize()) {
        ComicCoverImage(
          comic = comic,
          modifier = Modifier.fillMaxSize(),
        )
        comic.rating?.let { rating ->
          Surface(
            modifier = Modifier.align(Alignment.TopEnd).padding(7.dp),
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
            border =
              BorderStroke(
                width = 0.5.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
              ),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Star,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(11.dp),
              )
              Text(
                text = toPersianDigitsString(
                  String.format(java.util.Locale.US, "%.1f", rating)
                ),
                style =
                  MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary,
              )
            }
          }
        }
      }
    }
    Text(
      text = comic.title,
      style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    Text(
      text = comicMetaLine(comic),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

/** «مانهوا • ۱۵۶ فصل» / «مانگا • ۹۸ صفحه» — only real numbers. */
@Composable
fun comicMetaLine(comic: ComicSummary): String {
  val typeLabel =
    stringResource(
      when (comic.type) {
        ComicType.MANGA -> R.string.comic_type_manga
        ComicType.MANHWA -> R.string.comic_type_manhwa
        ComicType.COMIC -> R.string.comic_type_comic
      }
    )
  val countLabel =
    when {
      comic.chapterCount != null && comic.chapterCount > 1 ->
        stringResource(
          R.string.comic_chapters_count,
          toPersianNumber(comic.chapterCount),
        )
      comic.pageCount != null ->
        stringResource(R.string.comic_pages_count, toPersianNumber(comic.pageCount))
      else -> null
    }
  return listOfNotNull(typeLabel, countLabel).joinToString(" • ")
}

@Composable
fun comicStatusLabel(status: ComicStatus): String =
  stringResource(
    when (status) {
      ComicStatus.ONGOING -> R.string.comic_status_ongoing
      ComicStatus.COMPLETED -> R.string.comic_status_completed
      ComicStatus.HIATUS -> R.string.comic_status_hiatus
      ComicStatus.UNKNOWN -> R.string.comic_status_unknown
    }
  )

/**
 * The single «کمیک هنتای» Adults-home row — header with «مشاهده
 * همه» plus a poster carousel, exactly like the other adult rows.
 */
fun LazyListScope.comicPosterCarouselSection(
  title: String,
  items: List<ComicSummary>,
  onSeeAllClick: (() -> Unit)?,
  onComicClick: (ComicSummary) -> Unit,
) {
  if (items.isEmpty()) return
  item(key = "adults_comics_header") {
    HomeSectionHeader(
      title = title,
      showSeeAll = onSeeAllClick != null,
      seeAllTestTag = "adults_comics_see_all",
      onSeeAllClick = onSeeAllClick,
    )
  }
  item(key = "adults_comics_row") {
    LazyRow(
      state = rememberStableLazyListState("home_row_adults_comics_scroll"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      modifier = Modifier.fillMaxWidth().testTag("adults_comics_carousel"),
    ) {
      items(items = items, key = { comic -> comic.id }) { comic ->
        ComicPosterCard(
          comic = comic,
          onClick = { onComicClick(comic) },
          modifier = Modifier.width(128.dp),
        )
      }
    }
  }
}

/** Three-column poster grid rows for search / see-all lists. */
fun LazyListScope.comicGridRows(
  items: List<ComicSummary>,
  keyPrefix: String,
  onComicClick: (ComicSummary) -> Unit,
  // fix257: callers in composition pass remember(items)-chunked
  // rows; this LazyListScope block is not a @Composable context,
  // so remember() cannot live here. Null keeps the old behaviour.
  rows: List<List<ComicSummary>>? = null,
) {
  val rows = rows ?: items.chunked(3)
  itemsIndexed(
    items = rows,
    key = { _, row -> keyPrefix + "_" + row.joinToString("_") { it.id } },
  ) { _, rowItems ->
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      rowItems.forEach { comic ->
        ComicPosterCard(
          comic = comic,
          onClick = { onComicClick(comic) },
          modifier = Modifier.weight(1f),
        )
      }
      repeat(3 - rowItems.size) {
        Spacer(modifier = Modifier.weight(1f))
      }
    }
  }
}
